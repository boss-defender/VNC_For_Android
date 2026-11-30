package com.vncguard.agent;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One persistent connection to one controller server.
 *
 * Threads: one connect/read loop, one writer, one heartbeat.  The read loop is
 * the only reader of the socket, which keeps the protocol in sync.  Control
 * messages are queued; screen frames are dropped when the queue is full so a
 * slow controller can never build seconds of latency.
 */
public final class Link {
    public enum State { STOPPED, CONNECTING, AUTHING, READY, RETRY_WAIT, DISCONNECTED }

    public interface Listener {
        void onLinkState(Link link);
        void onLinkReady(Link link, JSONObject ack);
        void onLinkJson(Link link, JSONObject obj);
        void onLinkBinary(Link link, int type, byte[] data);
        void onLinkClosed(Link link, String reason);
    }

    private static final class Out {
        final int type;
        final byte[] data;
        final boolean droppable;
        Out(int type, byte[] data, boolean droppable) {
            this.type = type; this.data = data; this.droppable = droppable;
        }
    }

    private static final class AuthException extends Exception {
        AuthException(String m) { super(m); }
    }

    /**
     * One transport candidate for a server.  A configured HTTPS server is
     * also tried on 443 (a tunnel edge), 8080 (plain WebSocket) and 9443
     * (raw TCP), so a phone that cannot reach the configured port still
     * finds the controller automatically.  Only the primary candidate uses
     * the configured certificate pin; the fallbacks use the normal trust
     * store (or the server's self-signed flag).
     */
    static final class Endpoint {
        final String type;
        final String host;
        final int port;
        final boolean primary;
        Endpoint(String type, String host, int port, boolean primary) {
            this.type = type; this.host = host; this.port = port; this.primary = primary;
        }
        String display() { return type + "://" + host + ":" + port; }
    }

    private final Context app;
    private final Config.Server server;
    private final Listener listener;
    private final List<Endpoint> endpoints = new ArrayList<>();
    private volatile Endpoint endpoint;
    private int endpointIndex = 0;
    private int endpointFailures = 0;
    private int preferredIndex = -1;   // last endpoint that completed a handshake
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final LinkedBlockingQueue<Out> queue = new LinkedBlockingQueue<>(512);
    private final AtomicLong bytesIn = new AtomicLong();
    private final AtomicLong bytesOut = new AtomicLong();

    private volatile State state = State.STOPPED;
    private volatile String lastError = "";
    private volatile String session = "";
    private volatile String serverName = "";
    private volatile long connectedAt = 0;
    private volatile long lastRecv = 0;
    private volatile long rtt = -1;
    private volatile Socket socket;
    private volatile Transport transport;
    private volatile SecureChannel channel;
    private Thread loopThread;
    private Thread writerThread;
    private Thread heartbeatThread;
    private volatile boolean authFailed = false;

    public Link(Context app, Config.Server server, Listener listener) {
        this.app = app.getApplicationContext();
        this.server = server;
        this.listener = listener;
        endpoints.addAll(endpointsFor(server));
        // Reconnect to the endpoint that worked last time first.  Without
        // this, every process restart (reboot, update, OEM kill) wasted a
        // 10 s timeout on the configured 8443 before falling back to the
        // Funnel's 443.
        int saved = Config.get(this.app).preferredEndpoint(server.id);
        if (saved > 0 && saved < endpoints.size()) {
            endpointIndex = saved;
            preferredIndex = saved;
        }
    }

    /** Transport candidates, configured endpoint first. */
    static List<Endpoint> endpointsFor(Config.Server server) {
        List<Endpoint> out = new ArrayList<>();
        addEndpoint(out, server.host, server.type, server.port, true);
        if ("https".equals(server.type)) {
            addEndpoint(out, server.host, "https", 443, false);
            addEndpoint(out, server.host, "https", 8443, false);
            addEndpoint(out, server.host, "http", 8080, false);
            addEndpoint(out, server.host, "tcp", 9443, false);
        } else if ("http".equals(server.type)) {
            addEndpoint(out, server.host, "https", 8443, false);
            addEndpoint(out, server.host, "https", 443, false);
            addEndpoint(out, server.host, "tcp", 9443, false);
        } else {
            addEndpoint(out, server.host, "https", 8443, false);
            addEndpoint(out, server.host, "https", 443, false);
            addEndpoint(out, server.host, "http", 8080, false);
        }
        return out;
    }

    private static void addEndpoint(List<Endpoint> out, String host, String type,
                                    int port, boolean primary) {
        if (port < 1 || port > 65535) return;
        for (Endpoint e : out) {
            if (e.type.equals(type) && e.port == port) return;
        }
        out.add(new Endpoint(type, host, port, primary));
    }

    public Config.Server server() { return server; }
    public String id() { return server.id; }
    public State state() { return state; }
    public boolean isReady() { return state == State.READY; }
    public String lastError() { return lastError; }
    public String endpoint() { Endpoint e = endpoint; return e == null ? "" : e.display(); }
    public String session() { return session; }
    public long connectedAt() { return connectedAt; }
    public long lastRecv() { return lastRecv; }
    public long rtt() { return rtt; }
    public long bytesIn() { return bytesIn.get(); }
    public long bytesOut() { return bytesOut.get(); }

    public void start() {
        if (!running.compareAndSet(false, true)) return;
        authFailed = false;
        loopThread = new Thread(this::runLoop, "link-" + server.host);
        loopThread.setDaemon(true);
        loopThread.start();
        Logx.d("Link", "start " + server.display());
    }

    public void stop() {
        if (!running.getAndSet(false)) return;
        closeTransport();
        if (loopThread != null) loopThread.interrupt();
        if (writerThread != null) writerThread.interrupt();
        if (heartbeatThread != null) heartbeatThread.interrupt();
        queue.clear();
        setState(State.STOPPED, "stopped");
    }

    private void runLoop() {
        while (running.get()) {
            authFailed = false;
            boolean hostAnswered = false;
            Endpoint ep = endpoints.get(endpointIndex);
            endpoint = ep;
            setState(State.CONNECTING, ep.display());
            try {
                Socket s;
                if ("https".equals(ep.type)) {
                    s = Tls.connectTls(ep.host, ep.port,
                            ep.primary ? server.pin : "", server.insecure, 3000);
                } else {
                    s = Tls.connectRaw(ep.host, ep.port, 3000);
                }
                socket = s;
                hostAnswered = true;
                if ("https".equals(ep.type) || "http".equals(ep.type)) {
                    transport = new WsTransport(s, ep.host, ep.port);
                } else {
                    transport = new TcpTransport(s);
                }
                transport.connect();
                setState(State.AUTHING, "");
                JSONObject ack = handshake();
                lastError = "";
                connectedAt = System.currentTimeMillis();
                lastRecv = connectedAt;
                preferredIndex = endpointIndex;
                Config.get(app).setPreferredEndpoint(server.id, endpointIndex);
                setState(State.READY, "");
                startWriter();
                startHeartbeat();
                listener.onLinkReady(this, ack);
                readerLoop();
                endpointFailures = 0;
            } catch (AuthException ae) {
                // The endpoint is reachable; the password/pin is the problem.
                // Rotating transports would only hide that.
                lastError = ae.getMessage();
                authFailed = true;
                Logx.w("Link", "auth failed for " + ep.display() + ": " + lastError);
            } catch (Exception e) {
                lastError = shortError(e);
                if (running.get()) {
                    Logx.w("Link", "connection " + ep.display() + ": " + lastError);
                    // An untried candidate rotates on the first failure (fast
                    // fallback from a dead 8443 to 443).  The last endpoint
                    // that actually completed a handshake gets one retry, so
                    // a brief network blip does not send the link hunting
                    // through the whole candidate list.  A connect timeout
                    // is not a blip — the peer had 3 s to answer — so it
                    // rotates immediately.
                    endpointFailures++;
                    boolean timedOut = e instanceof java.net.SocketTimeoutException;
                    int need;
                    if (hostAnswered) {
                        // The TCP handshake completed: this is the right
                        // host, its service is just restarting (502, reset,
                        // closed). Keep knocking here — a controller that is
                        // being restarted comes back in seconds. The
                        // endpoint that last worked is never abandoned while
                        // the host still answers; other ports get 15 tries.
                        need = (endpointIndex == preferredIndex) ? Integer.MAX_VALUE : 15;
                    } else {
                        need = (endpointIndex == preferredIndex && !timedOut) ? 2 : 1;
                    }
                    if (endpointFailures >= need && endpoints.size() > 1) {
                        endpointIndex = (endpointIndex + 1) % endpoints.size();
                        endpointFailures = 0;
                    }
                }
            } finally {
                stopWorkerThreads();
                closeTransport();
                if (state != State.STOPPED) setState(State.DISCONNECTED, lastError);
                listener.onLinkClosed(this, lastError);
            }
            if (!running.get()) break;
            // Retry every second, always. This is a remote-support agent: the
            // user expects the phone to reappear the moment it regains Wi-Fi
            // or wakes from sleep, not after a backoff timer. A failed
            // connect attempt is cheap (SYN or TCP RST). Only a wrong
            // password/pin backs off, because that is a config problem and
            // hammering it would just fill the server log.
            int wait = authFailed ? 30000 : 1000;
            wait += (int) (Math.random() * (authFailed ? 1000 : 250));
            setState(State.RETRY_WAIT, lastError + " (retry in " + (wait / 1000) + "s)");
            try { Thread.sleep(wait); } catch (InterruptedException e) { break; }
        }
        setState(State.STOPPED, "");
    }

    private JSONObject handshake() throws IOException, AuthException {
        if (socket != null) socket.setSoTimeout(20000);
        Wire.Msg first = transport.recv();
        JSONObject auth = parse(first);
        if (auth == null) throw new IOException("bad auth message");
        String t = auth.optString("t");
        if ("error".equals(t)) throw new AuthException(auth.optString("error", "server error"));
        if (!"auth".equals(t)) throw new IOException("expected auth, got " + t);
        byte[] nonce;
        try { nonce = Crypto.unb64(auth.getString("nonce")); }
        catch (Exception e) { throw new IOException("bad auth nonce"); }
        byte[] authKey = Config.get(app).authKey();
        if (authKey == null) throw new AuthException("no password configured");
        byte[] proof = Crypto.hmacSha256(authKey, nonce);
        byte[] clientNonce = Crypto.random(32);
        JSONObject hello = new JSONObject();
        try {
            hello.put("t", "hello");
            hello.put("v", Wire.PROTO);
            hello.put("proof", Crypto.hex(proof));
            hello.put("client_nonce", Crypto.b64(clientNonce));
            hello.put("instance", Config.get(app).instanceId());
            hello.put("device", DeviceInfo.json(app));
            JSONArray caps = new JSONArray();
            caps.put("screen");
            caps.put("input");
            caps.put("files");
            caps.put("shell");
            caps.put("camera");
            caps.put("sms");
            caps.put("contacts");
            caps.put("calls");
            caps.put("location");
            caps.put("notifications");
            caps.put("admin");
            caps.put("ime");
            caps.put("root");
            hello.put("caps", caps);
        } catch (Exception e) {
            throw new IOException("cannot build hello", e);
        }
        transport.send(Wire.T_JSON, hello.toString().getBytes(StandardCharsets.UTF_8));
        Wire.Msg second = transport.recv();
        JSONObject ack = parse(second);
        if (ack == null) throw new IOException("bad hello_ack");
        String at = ack.optString("t");
        if ("error".equals(at)) throw new AuthException(ack.optString("error", "authentication failed"));
        if (!"hello_ack".equals(at)) throw new IOException("expected hello_ack, got " + at);
        int serverProto = ack.optInt("v", Wire.PROTO);
        if (serverProto > Wire.PROTO) {
            // Forward-compatible: the v1 frames are a subset of the newer
            // protocol, so keep the link instead of refusing a new controller.
            Logx.w("Link", "controller speaks v" + serverProto + "; using v" + Wire.PROTO + " frames");
        }
        session = ack.optString("session", "");
        serverName = ack.optString("server", "");
        boolean secure = ack.optBoolean("secure", false);
        // The controller decides: when its own socket is plaintext (e.g. a
        // TLS-terminating Funnel/Serve in front of it) it sets secure=true
        // and sends a server nonce. Honour that even if our socket is TLS —
        // the two TLS views differ behind a proxy, and only the controller
        // knows what the last hop looks like.
        if (secure) {
            byte[] serverNonce;
            try { serverNonce = Crypto.unb64(ack.getString("server_nonce")); }
            catch (Exception e) { throw new IOException("missing server_nonce"); }
            byte[] salt = new byte[clientNonce.length + serverNonce.length];
            System.arraycopy(clientNonce, 0, salt, 0, clientNonce.length);
            System.arraycopy(serverNonce, 0, salt, clientNonce.length, serverNonce.length);
            byte[] key = Crypto.hkdf(authKey, salt, Wire.SESSION_INFO.getBytes(StandardCharsets.UTF_8), 32);
            channel = new SecureChannel(key, true);
        } else {
            channel = null;
        }
        // The heartbeat pings every 1 s and gives up after 5 s of silence.
        if (socket != null) socket.setSoTimeout(7000);
        Logx.d("Link", "ready " + endpoint() + " session=" + session + " secure=" + secure);
        return ack;
    }

    private JSONObject parse(Wire.Msg m) {
        try {
            if (m.type == Wire.T_JSON) {
                String s = new String(m.data, StandardCharsets.UTF_8).trim();
                if (s.startsWith("{")) return new JSONObject(s);
            }
            // Be liberal: some controllers send JSON as a binary frame without
            // our one-byte type prefix.
            String s = new String(m.data, StandardCharsets.UTF_8).trim();
            if (s.startsWith("{")) return new JSONObject(s);
        } catch (Exception ignored) {}
        return null;
    }

    private void readerLoop() throws IOException {
        while (running.get() && state == State.READY) {
            Wire.Msg m = transport.recv();
            if (m.type == Wire.T_ENC) {
                SecureChannel ch = channel;
                if (ch == null) throw new IOException("unexpected encrypted frame");
                m = ch.open(m);
            }
            lastRecv = System.currentTimeMillis();
            bytesIn.addAndGet(m.data.length + 1);
            if (m.type == Wire.T_JSON) {
                JSONObject o = parse(m);
                if (o == null) {
                    Logx.w("Link", "bad JSON from " + endpoint());
                    continue;
                }
                String t = o.optString("t");
                if ("ping".equals(t)) {
                    JSONObject p = new JSONObject();
                    try { p.put("t", "pong"); p.put("ts", o.optLong("ts", System.currentTimeMillis())); } catch (Exception ignored) {}
                    sendJson(p);
                    continue;
                }
                if ("pong".equals(t)) {
                    long ts = o.optLong("ts", 0);
                    if (ts > 0) rtt = Math.max(0, System.currentTimeMillis() - ts);
                    continue;
                }
                if ("bye".equals(t)) throw new IOException("server closed the link");
                listener.onLinkJson(this, o);
            } else if (m.type == Wire.T_PING) {
                send(Wire.T_PONG, new byte[0], false);
            } else if (m.type == Wire.T_PONG) {
                // heartbeat reply
            } else {
                listener.onLinkBinary(this, m.type, m.data);
            }
        }
    }

    public boolean sendJson(JSONObject o) {
        return send(Wire.T_JSON, o.toString().getBytes(StandardCharsets.UTF_8), false);
    }

    public boolean send(int type, byte[] payload, boolean droppable) {
        if (state != State.READY) return false;
        // Frames are sealed by the writer thread, not here: two command
        // threads sealing concurrently can take nonces in one order and
        // enqueue them in another, which the peer rejects as "out of order".
        Out out = new Out(type, payload, droppable);
        if (droppable) {
            if (queue.offer(out)) return true;
            // Newest-frame-wins: evict an older *droppable* frame only. A
            // control frame must never be discarded to make room for a screen
            // frame, and re-offering an evicted control frame can race with
            // the writer and lose it.
            for (Out old : queue) {
                if (old.droppable && queue.remove(old)) return queue.offer(out);
            }
            return false;
        }
        try {
            if (!queue.offer(out, 5, TimeUnit.SECONDS)) {
                lastError = "send queue full";
                closeTransport();
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void startWriter() {
        writerThread = new Thread(() -> {
            try {
                while (running.get() && state == State.READY) {
                    Out o = queue.take();
                    Transport tr = transport;
                    if (tr == null) break;
                    SecureChannel ch = channel;
                    if (ch != null) {
                        Wire.Msg sealed = ch.seal(o.type, o.data);
                        tr.send(sealed.type, sealed.data);
                        bytesOut.addAndGet(sealed.data.length + 1);
                    } else {
                        tr.send(o.type, o.data);
                        bytesOut.addAndGet(o.data.length + 1);
                    }
                }
            } catch (InterruptedException ignored) {
            } catch (Exception e) {
                if (running.get()) {
                    lastError = shortError(e);
                    Logx.w("Link", "writer " + endpoint() + ": " + lastError);
                    closeTransport();
                }
            }
        }, "link-writer-" + server.host);
        writerThread.setDaemon(true);
        writerThread.start();
    }

    private void startHeartbeat() {
        heartbeatThread = new Thread(() -> {
            try {
                while (running.get() && state == State.READY) {
                    Thread.sleep(1000);
                    if (state != State.READY) break;
                    long now = System.currentTimeMillis();
                    // Five missed pings: a silently dead path (Wi-Fi roamed,
                    // NAT expired, Funnel gone) is noticed in ~5 s, not 15.
                    // A frame still arriving byte by byte counts as alive:
                    // a 256 KiB upload chunk over a tunnel can take seconds.
                    Transport tr = transport;
                    long seen = lastRecv;
                    if (tr != null) seen = Math.max(seen, tr.lastActivity());
                    if (now - seen > 5000) {
                        lastError = "heartbeat timeout";
                        closeTransport();
                        break;
                    }
                    JSONObject p = new JSONObject();
                    try { p.put("t", "ping"); p.put("ts", now); } catch (Exception ignored) {}
                    sendJson(p);
                }
            } catch (InterruptedException ignored) {
            }
        }, "link-heartbeat-" + server.host);
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    private void stopWorkerThreads() {
        if (writerThread != null) { writerThread.interrupt(); writerThread = null; }
        if (heartbeatThread != null) { heartbeatThread.interrupt(); heartbeatThread = null; }
        queue.clear();
    }

    private void closeTransport() {
        Transport tr = transport;
        transport = null;
        channel = null;
        if (tr != null) {
            try { tr.close(); } catch (Exception ignored) {}
        }
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void setState(State s, String err) {
        if (s == state && (err == null || err.equals(lastError))) return;
        state = s;
        if (err != null && !err.isEmpty()) lastError = err;
        try { listener.onLinkState(this); } catch (Exception ignored) {}
    }

    private static String shortError(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        if (m.length() > 240) m = m.substring(0, 240);
        return m;
    }

    public JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", server.id);
            o.put("name", server.name);
            o.put("type", server.type);
            o.put("host", server.host);
            o.put("port", server.port);
            o.put("endpoint", endpoint());
            o.put("enabled", server.enabled);
            o.put("state", state.name().toLowerCase(Locale.US));
            o.put("error", lastError);
            o.put("session", session);
            o.put("server", serverName);
            o.put("connected_at", connectedAt);
            o.put("last_recv", lastRecv);
            o.put("rtt", rtt);
            o.put("bytes_in", bytesIn());
            o.put("bytes_out", bytesOut());
            o.put("queue", queue.size());
        } catch (Exception ignored) {}
        return o;
    }
}
