package com.vncguard.agent;

import android.system.Os;
import android.system.OsConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs shell commands as the app user, or as root when su is available. */
public final class ShellRunner {
    public interface Emitter {
        void out(String stream, String text);
        boolean canceled();
    }

    public static final class Result {
        public int exit = -1;
        public boolean timeout;
        public boolean canceled;
        public String error = "";
    }

    private ShellRunner() {}

    public static Result run(String command, boolean root, int timeoutSec, File cwd, Emitter emitter) {
        return run(command, root, timeoutSec, cwd, null, emitter);
    }

    /**
     * @param tmpDir value for TMPDIR; many tools (python tempfile, sort) fail
     *               without a writable temp directory on Android.
     */
    public static Result run(String command, boolean root, int timeoutSec, File cwd,
                             File tmpDir, Emitter emitter) {
        Result r = new Result();
        if (command == null) command = "";
        // setsid gives the command its own process group, so a timeout or
        // cancel can kill the whole pipeline instead of leaving orphans.
        List<String> argv = new ArrayList<>();
        argv.add("setsid");
        if (root) {
            if (!Root.hasRoot()) {
                r.error = "root is not available";
                return r;
            }
            argv.add("su");
            argv.add("-c");
            argv.add(command);
        } else {
            argv.add("sh");
            argv.add("-c");
            argv.add(command);
        }
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null && cwd.isDirectory()) pb.directory(cwd);
        Map<String, String> env = pb.environment();
        env.put("TERM", "dumb");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        if (!env.containsKey("HOME")) {
            env.put("HOME", new File("/sdcard").isDirectory() ? "/sdcard"
                    : (cwd == null ? "/" : cwd.getAbsolutePath()));
        }
        if (cwd != null) env.put("PWD", cwd.getAbsolutePath());
        File pidFile = null;
        if (tmpDir != null) {
            try {
                if (!tmpDir.isDirectory()) tmpDir.mkdirs();
                if (tmpDir.isDirectory()) {
                    env.put("TMPDIR", tmpDir.getAbsolutePath());
                    pidFile = new File(tmpDir, "run-" + Long.toHexString(System.nanoTime()) + ".pid");
                }
            } catch (Exception ignored) {}
        }
        // The shell writes its own pid, so a timeout can kill the whole
        // process group without java.lang.Process.pid() (API 26+ only and
        // hidden by --release 8).
        if (pidFile != null) {
            argv.set(argv.size() - 1,
                    "echo $$ > '" + pidFile.getAbsolutePath() + "'; " + command);
        }
        pb.redirectErrorStream(false);
        Process p = null;
        try {
            p = pb.start();
            final Process proc = p;
            Thread out = reader(proc.getInputStream(), "stdout", emitter, r);
            Thread err = reader(proc.getErrorStream(), "stderr", emitter, r);
            out.start();
            err.start();
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutSec) * 1000L;
            while (true) {
                try {
                    r.exit = p.exitValue();
                    break;
                } catch (IllegalThreadStateException running) {
                    if (emitter != null && emitter.canceled()) {
                        r.canceled = true;
                        kill(p, pidFile);
                        break;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        r.timeout = true;
                        kill(p, pidFile);
                        break;
                    }
                    try { Thread.sleep(40); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        kill(p, pidFile);
                        r.canceled = true;
                        break;
                    }
                }
            }
            try { out.join(800); } catch (InterruptedException ignored) {}
            try { err.join(800); } catch (InterruptedException ignored) {}
            if (r.exit < 0 && !r.timeout && !r.canceled) {
                try { r.exit = p.exitValue(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            r.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (p != null) kill(p, pidFile);
        }
        if (pidFile != null) {
            try { pidFile.delete(); } catch (Exception ignored) {}
        }
        return r;
    }

    private static Thread reader(final InputStream in, final String stream, final Emitter emitter, final Result r) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            StringBuilder pending = new StringBuilder();
            long last = System.currentTimeMillis();
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (emitter != null && emitter.canceled()) break;
                    String s = new String(buf, 0, n, StandardCharsets.UTF_8);
                    pending.append(s);
                    long now = System.currentTimeMillis();
                    if (pending.length() >= 4096 || now - last >= 80) {
                        if (emitter != null) emitter.out(stream, pending.toString());
                        pending.setLength(0);
                        last = now;
                    }
                }
            } catch (IOException ignored) {
            } finally {
                if (emitter != null && pending.length() > 0) emitter.out(stream, pending.toString());
                try { in.close(); } catch (IOException ignored) {}
            }
        }, "shell-" + stream);
        t.setDaemon(true);
        return t;
    }

    private static void kill(Process p, File pidFile) {
        // SIGKILL the whole session so pipelines and background children die
        // with the command instead of surviving as orphans.
        int pid = readPid(pidFile);
        if (pid > 1) {
            try { Os.kill(-ShellSession.groupOf(pid), OsConstants.SIGKILL); } catch (Exception ignored) {}
        }
        try { p.destroy(); } catch (Exception ignored) {}
        try {
            Thread.sleep(150);
            p.destroy();
        } catch (Exception ignored) {}
    }

    private static int readPid(File f) {
        if (f == null) return -1;
        for (int i = 0; i < 10; i++) {
            try {
                if (f.isFile()) {
                    byte[] raw = new byte[(int) Math.min(f.length(), 32)];
                    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                        int off = 0, n;
                        while (off < raw.length && (n = in.read(raw, off, raw.length - off)) > 0) {
                            off += n;
                        }
                        if (off > 0) raw = java.util.Arrays.copyOf(raw, off);
                    }
                    int pid = Integer.parseInt(new String(raw, StandardCharsets.UTF_8).trim());
                    if (pid > 1) return pid;
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
        }
        return -1;
    }

    public static String simple(String command, boolean root, int timeoutSec) {
        final StringBuilder sb = new StringBuilder();
        Result r = run(command, root, timeoutSec, null, new Emitter() {
            @Override public void out(String stream, String text) {
                if (sb.length() < 1024 * 1024) sb.append(text);
            }
            @Override public boolean canceled() { return false; }
        });
        if (r.error != null && !r.error.isEmpty()) sb.append("\n[error] ").append(r.error);
        return sb.toString();
    }
}
