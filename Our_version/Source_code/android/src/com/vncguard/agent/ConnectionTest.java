package com.vncguard.agent;

import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Connection doctor for a configured server.  It walks the same candidate
 * list and the same stages as Link (TCP, TLS, WebSocket upgrade or raw auth
 * frame) and reports each endpoint's result, so a user can tell a dead port
 * from a rejected certificate or a proxy with no backend.
 */
public final class ConnectionTest {
    private ConnectionTest() {}

    public static String run(Config.Server s) {
        StringBuilder sb = new StringBuilder();
        for (Link.Endpoint ep : Link.endpointsFor(s)) {
            Socket sock = null;
            long t0 = System.currentTimeMillis();
            try {
                if ("https".equals(ep.type)) {
                    sock = Tls.connectTls(ep.host, ep.port,
                            ep.primary ? s.pin : "", s.insecure, 6000);
                } else {
                    sock = Tls.connectRaw(ep.host, ep.port, 6000);
                }
                long ms = System.currentTimeMillis() - t0;
                if ("https".equals(ep.type) || "http".equals(ep.type)) {
                    WsTransport ws = new WsTransport(sock, ep.host, ep.port);
                    ws.connect();
                    ws.close();
                    sock = null;
                    sb.append(ep.display()).append(": OK, WebSocket 101 (").append(ms).append(" ms)\n");
                } else {
                    sock.setSoTimeout(4000);
                    TcpTransport t = new TcpTransport(sock);
                    t.connect();
                    Wire.Msg m = t.recv();
                    String body = new String(m.data, StandardCharsets.UTF_8);
                    boolean auth = m.type == Wire.T_JSON && body.contains("\"auth\"");
                    t.close();
                    sock = null;
                    sb.append(ep.display()).append(auth
                            ? ": OK, controller auth frame (" + ms + " ms)\n"
                            : ": unexpected first frame (" + ms + " ms)\n");
                }
                sb.append("\nResult: reachable via ").append(ep.display());
                return sb.toString();
            } catch (Exception e) {
                sb.append(ep.display()).append(": ")
                        .append(e.getClass().getSimpleName()).append(": ")
                        .append(e.getMessage()).append('\n');
            } finally {
                if (sock != null) {
                    try { sock.close(); } catch (Exception ignored) {}
                }
            }
        }
        sb.append("\nResult: no candidate is reachable");
        return sb.toString();
    }
}
