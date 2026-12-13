package com.vncguard.agent;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLSocket;

/**
 * Minimal RFC 6455 client.  One binary WebSocket message carries
 * [type][payload]; text messages are accepted as JSON for controller
 * compatibility.  Client frames are masked, as required by RFC 6455.
 */
public final class WsTransport implements Transport {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private final Socket socket;
    private final String host;
    private final int port;
    private InputStream in;
    private OutputStream out;
    private final Object sendLock = new Object();
    private volatile boolean closed;
    private volatile long lastActivity;

    public WsTransport(Socket socket, String host, int port) {
        this.socket = socket;
        this.host = host;
        this.port = port;
    }

    @Override public void connect() throws IOException {
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(15000);
        InputStream rawIn = socket.getInputStream();
        OutputStream rawOut = socket.getOutputStream();

        byte[] keyBytes = Crypto.random(16);
        String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
        String hostHeader = host;
        boolean defaultPort = ("https".equals(scheme()) && port == 443) || ("http".equals(scheme()) && port == 80);
        if (!defaultPort) {
            if (host.indexOf(':') >= 0) hostHeader = "[" + host + "]:" + port;
            else hostHeader = host + ":" + port;
        }
        String req = "GET " + Wire.WS_URI + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: " + Wire.WS_PROTOCOL + "\r\n"
                + "User-Agent: " + Wire.USER_AGENT + "\r\n"
                + "\r\n";
        rawOut.write(req.getBytes(StandardCharsets.ISO_8859_1));
        rawOut.flush();

        ByteArrayOutputStream head = new ByteArrayOutputStream(1024);
        int state = 0;
        int total = 0;
        while (state < 4) {
            int b = rawIn.read();
            if (b < 0) throw new EOFException("connection closed during WebSocket handshake");
            head.write(b);
            total++;
            if (total > 16 * 1024) throw new IOException("WebSocket handshake header too large");
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') state++;
            else state = (b == '\r') ? 1 : 0;
        }
        String[] lines = head.toString("ISO-8859-1").split("\r\n");
        if (lines.length == 0) throw new IOException("empty WebSocket response");
        String status = lines[0];
        if (!status.contains(" 101")) throw new IOException("WebSocket handshake failed: " + status);
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US), lines[i].substring(c + 1).trim());
        }
        String accept = headers.get("sec-websocket-accept");
        String want;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            want = Base64.encodeToString(md.digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1)), Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IOException("SHA-1 unavailable", e);
        }
        if (accept == null || !accept.equals(want)) throw new IOException("bad Sec-WebSocket-Accept");

        in = new BufferedInputStream(rawIn, 128 * 1024);
        out = new BufferedOutputStream(rawOut, 128 * 1024);
        socket.setSoTimeout(0);
    }

    private String scheme() { return socket instanceof SSLSocket ? "https" : "http"; }

    @Override public void send(int type, byte[] payload) throws IOException {
        byte[] frame = new byte[1 + (payload == null ? 0 : payload.length)];
        frame[0] = (byte) type;
        if (payload != null && payload.length > 0) System.arraycopy(payload, 0, frame, 1, payload.length);
        sendFrame(0x2, frame);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed) throw new IOException("closed");
        int len = payload == null ? 0 : payload.length;
        if (len > Wire.MAX_FRAME) throw new IOException("WebSocket frame too large");
        byte[] mask = Crypto.random(4);
        ByteArrayOutputStream h = new ByteArrayOutputStream(14);
        h.write(0x80 | (opcode & 0x0f));
        if (len < 126) {
            h.write(0x80 | len);
        } else if (len <= 0xffff) {
            h.write(0x80 | 126);
            h.write((len >>> 8) & 0xff);
            h.write(len & 0xff);
        } else {
            h.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) h.write((int) (((long) len >>> (8 * i)) & 0xff));
        }
        h.write(mask, 0, 4);
        byte[] header = h.toByteArray();
        byte[] body = new byte[len];
        for (int i = 0; i < len; i++) body[i] = (byte) (payload[i] ^ mask[i & 3]);
        synchronized (sendLock) {
            out.write(header);
            if (len > 0) out.write(body);
            out.flush();
        }
    }

    @Override public Wire.Msg recv() throws IOException {
        ByteArrayOutputStream fragments = null;
        int fragmentType = -1;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) throw new EOFException("peer closed");
            lastActivity = System.currentTimeMillis();
            int b1 = in.read();
            if (b1 < 0) throw new EOFException("peer closed");
            lastActivity = System.currentTimeMillis();
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                len = ((long) readByte() << 8) | readByte();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            if (len < 0 || len > Wire.MAX_FRAME) throw new IOException("WebSocket payload too large: " + len);
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(mask, 0, 4);
            }
            byte[] data = new byte[(int) len];
            readFully(data, 0, data.length);
            if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];

            if (opcode == 0x8) {
                try { sendFrame(0x8, new byte[0]); } catch (Exception ignored) {}
                throw new EOFException("WebSocket closed by peer");
            } else if (opcode == 0x9) {
                try { sendFrame(0xA, data); } catch (Exception ignored) {}
                continue;
            } else if (opcode == 0xA) {
                continue;
            } else if (opcode == 0x1 || opcode == 0x2) {
                if (fin) return message(opcode, data);
                fragments = new ByteArrayOutputStream();
                fragments.write(data);
                fragmentType = opcode;
            } else if (opcode == 0x0) {
                if (fragments == null) throw new IOException("unexpected continuation");
                if (fragments.size() + (long) data.length > Wire.MAX_FRAME) {
                    throw new IOException("fragmented message too large");
                }
                fragments.write(data);
                if (fin) {
                    byte[] all = fragments.toByteArray();
                    return message(fragmentType, all);
                }
            } else {
                throw new IOException("unknown WebSocket opcode " + opcode);
            }
        }
    }

    private Wire.Msg message(int opcode, byte[] data) throws IOException {
        if (opcode == 0x1) return new Wire.Msg(Wire.T_JSON, data);
        if (data.length < 1) throw new IOException("empty binary message");
        int type = data[0] & 0xff;
        byte[] payload = new byte[data.length - 1];
        System.arraycopy(data, 1, payload, 0, payload.length);
        return new Wire.Msg(type, payload);
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("peer closed");
        lastActivity = System.currentTimeMillis();
        return b;
    }

    private void readFully(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) throw new EOFException("peer closed");
            lastActivity = System.currentTimeMillis();
            off += n;
            len -= n;
        }
    }

    @Override public long lastActivity() { return lastActivity; }

    @Override public void close() {
        // Send the close frame while the socket is still open; sendFrame()
        // refuses to write once `closed` is set.
        try { sendFrame(0x8, new byte[0]); } catch (Exception ignored) {}
        closed = true;
        try { socket.close(); } catch (Exception ignored) {}
    }

    @Override public String description() { return isTls() ? "wss" : "ws"; }

    @Override public boolean isTls() { return socket instanceof SSLSocket; }
}
