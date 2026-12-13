package com.vncguard.agent;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Password derivation, HMAC authentication, HKDF and AES-GCM.
 * PBKDF2 is implemented with HMAC-SHA256 so it works on Android 7 (API 24),
 * where PBKDF2WithHmacSHA256 is not guaranteed to exist.
 */
public final class Crypto {
    public static final int PBKDF2_ITERATIONS = 120000;
    public static final int KEY_BYTES = 32;
    private static final byte[] AUTH_SALT = "vncguard-auth-v1".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RNG = new SecureRandom();

    private Crypto() {}

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static String randomHex(int n) { return hex(random(n)); }

    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    /** PBKDF2-HMAC-SHA256, RFC 8018. One Mac instance is reused: doFinal() resets it. */
    public static byte[] pbkdf2(byte[] password, byte[] salt, int iterations, int dkLen) {
        if (iterations < 1) throw new IllegalArgumentException("iterations");
        final int hLen = 32;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        byte[] block = new byte[salt.length + 4];
        System.arraycopy(salt, 0, block, 0, salt.length);
        final Mac mac;
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(password, "HmacSHA256"));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
        for (int i = 1; i <= blocks; i++) {
            block[salt.length] = (byte) (i >>> 24);
            block[salt.length + 1] = (byte) (i >>> 16);
            block[salt.length + 2] = (byte) (i >>> 8);
            block[salt.length + 3] = (byte) i;
            byte[] u = mac.doFinal(block);
            byte[] t = u.clone();
            for (int j = 1; j < iterations; j++) {
                u = mac.doFinal(u);
                for (int k = 0; k < hLen; k++) t[k] ^= u[k];
            }
            System.arraycopy(t, 0, out, (i - 1) * hLen, hLen);
        }
        return Arrays.copyOf(out, dkLen);
    }

    public static byte[] deriveAuthKey(String password) {
        return pbkdf2(password.getBytes(StandardCharsets.UTF_8), AUTH_SALT, PBKDF2_ITERATIONS, KEY_BYTES);
    }

    public static byte[] passwordHash(String password, byte[] salt) {
        return pbkdf2(password.getBytes(StandardCharsets.UTF_8), salt, PBKDF2_ITERATIONS, KEY_BYTES);
    }

    /** HKDF-SHA256 (extract + expand). */
    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) {
        byte[] prk = hmacSha256(salt == null ? new byte[32] : salt, ikm);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] t = new byte[0];
        int counter = 1;
        while (out.size() < length) {
            Mac mac;
            try {
                mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            mac.update(t);
            if (info != null) mac.update(info);
            mac.update((byte) counter);
            t = mac.doFinal();
            out.write(t, 0, t.length);
            counter++;
        }
        byte[] all = out.toByteArray();
        return Arrays.copyOf(all, length);
    }

    public static byte[] aesGcmEncrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            if (aad != null) c.updateAAD(aad);
            return c.doFinal(plaintext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-GCM encrypt failed", e);
        }
    }

    public static byte[] aesGcmDecrypt(byte[] key, byte[] nonce, byte[] ciphertext, byte[] aad) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            if (aad != null) c.updateAAD(aad);
            return c.doFinal(ciphertext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-GCM decrypt failed", e);
        }
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) return false;
        int diff = a.length ^ b.length;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }

    public static String hex(byte[] b) {
        if (b == null) return "";
        char[] out = new char[b.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 15];
        }
        return new String(out);
    }

    public static byte[] unhex(String s) {
        if (s == null) return new byte[0];
        StringBuilder clean = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.digit(c, 16) >= 0) clean.append(c);
        }
        if ((clean.length() & 1) != 0) throw new IllegalArgumentException("odd hex");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(clean.charAt(i * 2), 16) << 4)
                    | Character.digit(clean.charAt(i * 2 + 1), 16));
        }
        return out;
    }

    public static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }

    public static byte[] unb64(String s) {
        if (s == null) return new byte[0];
        return Base64.decode(s, Base64.NO_WRAP);
    }

    public static String sha256Hex(byte[] b) { return hex(sha256(b)); }

    /** Normalize a SHA-256 certificate pin: accepts colons, spaces, sha256/ prefix. */
    public static String normalizePin(String pin) {
        if (pin == null) return "";
        String p = pin.trim().toLowerCase();
        if (p.startsWith("sha256/")) p = p.substring(7);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.digit(c, 16) >= 0) sb.append(c);
        }
        return sb.toString();
    }
}
