package com.vncguard.agent;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Interface implemented by raw TCP and WebSocket transports. */
public interface Transport {
    void connect() throws IOException;
    void send(int type, byte[] payload) throws IOException;
    Wire.Msg recv() throws IOException;
    void close();
    String description();
    boolean isTls();

    /**
     * Wall-clock time of the last byte read from the socket, or 0 when the
     * transport cannot report it. The heartbeat uses this so a large frame
     * arriving slowly over a tunnel is not mistaken for a dead peer.
     */
    default long lastActivity() { return 0; }
}
