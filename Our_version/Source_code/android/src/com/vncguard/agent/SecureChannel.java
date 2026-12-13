package com.vncguard.agent;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * AES-256-GCM for non-TLS transports (HTTP/TCP).  The session key is derived
 * from the password auth key and both handshake nonces.  Frames are ordered by
 * the transport, so a strict per-direction counter rejects replay/reorder.
 */
public final class SecureChannel {
    private static final byte[] AAD = "vncguard-frame-v1".getBytes(StandardCharsets.UTF_8);
    private final byte[] key;
    private final int txDir;
    private final int rxDir;
    private long tx = 0;
    private long rx = 0;
    private final Object txLock = new Object();
    private final Object rxLock = new Object();

    public SecureChannel(byte[] key, boolean client) {
        this.key = key;
        this.txDir = client ? 1 : 2;
        this.rxDir = client ? 2 : 1;
    }

    public Wire.Msg seal(int type, byte[] payload) {
        byte[] plain = new byte[1 + (payload == null ? 0 : payload.length)];
        plain[0] = (byte) type;
        if (payload != null && payload.length > 0) System.arraycopy(payload, 0, plain, 1, payload.length);
        byte[] nonce;
        synchronized (txLock) {
            nonce = nonce(txDir, tx);
            tx++;
        }
        byte[] ct = Crypto.aesGcmEncrypt(key, nonce, plain, AAD);
        byte[] out = new byte[nonce.length + ct.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(ct, 0, out, nonce.length, ct.length);
        return new Wire.Msg(Wire.T_ENC, out);
    }

    public Wire.Msg open(Wire.Msg msg) {
        if (msg.type != Wire.T_ENC) return msg;
        if (msg.data.length < 12 + 16) throw new IllegalStateException("short encrypted frame");
        byte[] nonce = new byte[12];
        System.arraycopy(msg.data, 0, nonce, 0, 12);
        byte[] ct = new byte[msg.data.length - 12];
        System.arraycopy(msg.data, 12, ct, 0, ct.length);
        long counter;
        synchronized (rxLock) {
            counter = rx;
            rx++;
        }
        if (!Crypto.constantTimeEquals(nonce, nonce(rxDir, counter))) {
            throw new IllegalStateException("encrypted frame out of order");
        }
        byte[] plain = Crypto.aesGcmDecrypt(key, nonce, ct, AAD);
        if (plain.length < 1) throw new IllegalStateException("empty plaintext");
        byte[] payload = new byte[plain.length - 1];
        System.arraycopy(plain, 1, payload, 0, payload.length);
        return new Wire.Msg(plain[0] & 0xff, payload);
    }

    private static byte[] nonce(int dir, long counter) {
        byte[] n = new byte[12];
        n[0] = (byte) (dir >>> 24);
        n[1] = (byte) (dir >>> 16);
        n[2] = (byte) (dir >>> 8);
        n[3] = (byte) dir;
        for (int i = 0; i < 8; i++) n[4 + i] = (byte) (counter >>> (56 - 8 * i));
        return n;
    }
}
