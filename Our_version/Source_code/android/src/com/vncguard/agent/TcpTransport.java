package com.vncguard.agent;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;

/** Raw TCP framing: 4-byte length, 1-byte type, payload. */
public final class TcpTransport implements Transport {
    private final Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private final Object sendLock = new Object();
    private volatile boolean closed;

    public TcpTransport(Socket socket) {
        this.socket = socket;
    }

    @Override public void connect() throws IOException {
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
        out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024));
    }

    @Override public void send(int type, byte[] payload) throws IOException {
        if (closed) throw new IOException("closed");
        int len = 1 + (payload == null ? 0 : payload.length);
        if (len > Wire.MAX_FRAME) throw new IOException("frame too large");
        synchronized (sendLock) {
            out.writeInt(len);
            out.writeByte(type & 0xff);
            if (payload != null && payload.length > 0) out.write(payload);
            out.flush();
        }
    }

    @Override public Wire.Msg recv() throws IOException {
        int len;
        try {
            len = in.readInt();
        } catch (EOFException e) {
            throw new EOFException("peer closed");
        }
        if (len < 1 || len > Wire.MAX_FRAME) throw new IOException("bad frame length " + len);
        int type = in.readUnsignedByte();
        byte[] data = new byte[len - 1];
        if (data.length > 0) in.readFully(data);
        return new Wire.Msg(type, data);
    }

    @Override public void close() {
        closed = true;
        try { socket.close(); } catch (Exception ignored) {}
    }

    @Override public String description() { return "tcp"; }

    @Override public boolean isTls() { return false; }
}
