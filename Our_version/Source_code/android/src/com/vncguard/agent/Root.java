package com.vncguard.agent;

import java.io.File;

/** Root detection and a cached capability flag. */
public final class Root {
    private static volatile long checkedAt = 0;
    private static volatile boolean cached = false;

    private Root() {}

    public static boolean hasRoot() {
        long now = System.currentTimeMillis();
        if (now - checkedAt < 30000) return cached;
        boolean found = false;
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/system/sd/xbin/su", "/system/bin/failsafe/su", "/data/local/su",
                "/data/local/bin/su", "/data/local/xbin/su", "/system/xbin/daemonsu"};
        for (String p : paths) {
            try {
                if (new File(p).exists()) { found = true; break; }
            } catch (Exception ignored) {}
        }
        if (!found) {
            String path = System.getenv("PATH");
            if (path != null) {
                for (String dir : path.split(":")) {
                    try {
                        if (new File(dir, "su").exists()) { found = true; break; }
                    } catch (Exception ignored) {}
                }
            }
        }
        cached = found;
        checkedAt = now;
        return found;
    }

    public static void invalidate() { checkedAt = 0; }
}
