package com.vncguard.agent;

import android.content.Intent;

/** Holds the one-shot MediaProjection consent result until the service uses it. */
public final class ScreenPermission {
    private static int resultCode = 0;
    private static Intent data = null;
    private static long at = 0;
    /** While the system consent dialog is expected, the accessibility
     *  service may click its allow button. Bounded so a stale flag can
     *  never click an unrelated "Allow" later. */
    private static volatile long consentUntil = 0;

    private ScreenPermission() {}

    public static void expectConsent(long ms) {
        consentUntil = System.currentTimeMillis() + Math.max(1000, ms);
    }

    public static boolean consentPending() {
        return consentUntil != 0 && System.currentTimeMillis() < consentUntil;
    }

    public static void consentDone() {
        consentUntil = 0;
    }

    public static synchronized void set(int code, Intent intent) {
        resultCode = code;
        data = intent;
        at = System.currentTimeMillis();
    }

    /** Consume the token; it may only be used once. */
    public static synchronized Object[] take() {
        if (data == null || System.currentTimeMillis() - at > 10 * 60 * 1000L) {
            resultCode = 0;
            data = null;
            return null;
        }
        Object[] out = new Object[]{resultCode, data};
        resultCode = 0;
        data = null;
        return out;
    }

    public static synchronized boolean available() {
        return data != null && System.currentTimeMillis() - at < 10 * 60 * 1000L;
    }
}
