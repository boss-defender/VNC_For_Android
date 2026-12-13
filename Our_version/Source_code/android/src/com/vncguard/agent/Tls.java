package com.vncguard.agent;

import android.util.Base64;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** TLS connection with optional SHA-256 certificate pinning. */
public final class Tls {
    private Tls() {}

    public static Socket connectRaw(String host, int port, int timeoutMs) throws IOException {
        Socket s = new Socket();
        tune(s);
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(timeoutMs);
        return s;
    }

    /**
     * Tuning for long-lived links across NAT, radio sleep and tunnels.
     *
     * SO_KEEPALIVE keeps NAT mappings from expiring while the link is idle;
     * dead-peer detection is the application heartbeat in Link (1 s ping,
     * 5 s silence) because Java exposes no TCP_KEEPIDLE knob, and
     * ParcelFileDescriptor.fromSocket() cannot be used to reach the raw fd
     * without risking the socket's descriptor being closed by a finalizer.
     * Buffers are sized before connect so the receive window scale is chosen
     * for them. Every knob is best-effort.
     */
    private static void tune(Socket s) {
        try { s.setTcpNoDelay(true); } catch (Exception ignored) {}
        try { s.setKeepAlive(true); } catch (Exception ignored) {}
        try { s.setSendBufferSize(512 * 1024); } catch (Exception ignored) {}
        try { s.setReceiveBufferSize(512 * 1024); } catch (Exception ignored) {}
    }

    public static SSLSocket connectTls(String host, int port, String pin, boolean insecure, int timeoutMs) throws IOException {
        Socket raw = connectRaw(host, port, timeoutMs);
        // The TCP connect timeout is deliberately short so a dead endpoint
        // does not stall the 1 s retry loop; the TLS handshake gets a more
        // generous budget because it starts only after the peer answered.
        try { raw.setSoTimeout(Math.max(timeoutMs, 8000)); } catch (Exception ignored) {}
        try {
            String normPin = Crypto.normalizePin(pin);
            SSLContext ctx = SSLContext.getInstance("TLS");
            TrustManager[] tms;
            if (insecure) {
                tms = new TrustManager[]{new TrustAll()};
            } else if (!normPin.isEmpty()) {
                tms = new TrustManager[]{new PinTrust(normPin)};
            } else {
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init((KeyStore) null);
                tms = tmf.getTrustManagers();
            }
            ctx.init(null, tms, new SecureRandom());
            SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
            ssl.setUseClientMode(true);
            SSLParameters p = ssl.getSSLParameters();
            List<String> protocols = new ArrayList<>();
            for (String v : ssl.getSupportedProtocols()) {
                if ("TLSv1.3".equals(v) || "TLSv1.2".equals(v)) protocols.add(v);
            }
            if (!protocols.isEmpty()) p.setProtocols(protocols.toArray(new String[0]));
            if (normPin.isEmpty() && !insecure) p.setEndpointIdentificationAlgorithm("HTTPS");
            else p.setEndpointIdentificationAlgorithm(null);
            if (!isIpLiteral(host)) {
                try {
                    List<SNIServerName> names = new ArrayList<>();
                    names.add(new SNIHostName(host));
                    p.setServerNames(names);
                } catch (Exception ignored) {}
            }
            ssl.setSSLParameters(p);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            return ssl;
        } catch (IOException e) {
            try { raw.close(); } catch (Exception ignored) {}
            throw e;
        } catch (Exception e) {
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("TLS: " + e.getMessage(), e);
        }
    }

    public static String fingerprint(X509Certificate cert) {
        try {
            return Crypto.hex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host == null) return false;
        if (host.indexOf(':') >= 0) return true;
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        for (String x : p) {
            try {
                int v = Integer.parseInt(x);
                if (v < 0 || v > 255) return false;
            } catch (Exception e) { return false; }
        }
        return true;
    }

    private static final class TrustAll implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    private static final class PinTrust implements X509TrustManager {
        private final String pin;
        PinTrust(String pin) { this.pin = pin; }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certs not accepted");
        }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("empty chain");
            chain[0].checkValidity();
            String got = fingerprint(chain[0]);
            if (!pin.equalsIgnoreCase(got)) {
                throw new CertificateException("certificate pin mismatch: expected " + pin + " got " + got);
            }
        }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
