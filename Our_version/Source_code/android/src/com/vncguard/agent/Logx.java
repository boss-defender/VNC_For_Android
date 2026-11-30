package com.vncguard.agent;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Tiny in-memory ring log so the UI and the controller can show what happened. */
public final class Logx {
    private static final int MAX = 800;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private Logx() {}

    public static void d(String tag, String msg) {
        android.util.Log.d("VNCGuard/" + tag, msg);
        add("D/" + tag + ": " + msg);
    }

    public static void w(String tag, String msg) {
        android.util.Log.w("VNCGuard/" + tag, msg);
        add("W/" + tag + ": " + msg);
    }

    public static void e(String tag, String msg) {
        android.util.Log.e("VNCGuard/" + tag, msg);
        add("E/" + tag + ": " + msg);
    }

    public static void e(String tag, String msg, Throwable t) {
        android.util.Log.e("VNCGuard/" + tag, msg, t);
        add("E/" + tag + ": " + msg + " :: " + (t == null ? "" : t.getClass().getSimpleName() + ": " + t.getMessage()));
    }

    private static void add(String line) {
        String stamped;
        synchronized (FMT) {
            stamped = FMT.format(new Date()) + " " + line;
        }
        synchronized (LOCK) {
            LINES.addLast(stamped);
            while (LINES.size() > MAX) LINES.removeFirst();
        }
    }

    public static String dump() {
        synchronized (LOCK) {
            StringBuilder sb = new StringBuilder();
            for (String s : LINES) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    public static void clear() {
        synchronized (LOCK) { LINES.clear(); }
    }
}
