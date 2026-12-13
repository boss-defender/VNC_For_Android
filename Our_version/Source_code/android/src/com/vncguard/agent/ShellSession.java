package com.vncguard.agent;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * One persistent shell per link.  The preferred mode is a real PTY: a tiny
 * bundled helper ({@code libptyexec.so}) allocates a pseudo-terminal, runs
 * `sh -i` on the slave and relays bytes, so interactive programs (a script
 * asking for numbers, y/n prompts, menus), echo, Tab completion, Ctrl+C and
 * job control (Ctrl+Z / bg) all behave like a terminal.  The helper's pidfile
 * carries the shell's pid; /proc/<pid>/stat field 8 gives the foreground
 * process group, which is what a "stop the running program" request needs.
 *
 * If the native helper is missing (unsupported ABI), the old pipe mode is
 * used: line commands, `read`, pipes and redirects work, but there is no tty.
 */
public final class ShellSession {
    private static final int HISTORY_MAX = 256 * 1024;
    private static final int KILL_WAIT_MS = 500;

    private final Link link;
    private final Context app;
    private final Object lock = new Object();

    private Process proc;
    private OutputStream stdin;
    private int pgid = -1;
    private String id = "";
    private boolean running;
    private boolean pty;
    private final StringBuilder history = new StringBuilder();
    private File pidFile;

    public ShellSession(AgentService service, Link link) {
        this.link = link;
        this.app = service.getApplicationContext();
    }

    // ------------------------------------------------------------------ open
    public JSONObject open(JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            boolean root = args.optBoolean("root", false);
            synchronized (lock) {
                if (args.optBoolean("restart", false)) close();
                if (running && proc != null && proc.isAlive()) {
                    out.put("ok", true);
                    out.put("session", id);
                    out.put("pid", pgid);
                    out.put("already", true);
                    out.put("running", true);
                    out.put("pty", pty);
                    out.put("history", historySnapshot());
                    return out;
                }
                if (root && !Root.hasRoot()) throw new Exception("root is not available");
                String cwd = pickCwd(args.optString("cwd", ""));
                id = Long.toHexString(System.currentTimeMillis() & 0xffffffL)
                        + Integer.toHexString((int) (Math.random() * 0xffff));
                pidFile = new File(app.getCacheDir(), "shell-" + id + ".pid");
                startLocked(root, cwd, args);
                out.put("ok", true);
                out.put("session", id);
                out.put("pid", pgid);
                out.put("already", false);
                out.put("running", true);
                out.put("cwd", cwd);
                out.put("root", root);
                out.put("pty", pty);
                out.put("history", historySnapshot());
                out.put("shell", root ? "su" : "/system/bin/sh");
            }
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "shell failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private String pickCwd(String requested) {
        if (!requested.isEmpty()) {
            try {
                File f = FileManager.resolve(app, requested, false);
                if (f.isDirectory()) return f.getAbsolutePath();
            } catch (Exception ignored) {}
        }
        File sdcard = new File("/sdcard");
        if (sdcard.isDirectory() && sdcard.canRead()) return "/sdcard";
        return app.getFilesDir().getAbsolutePath();
    }

    private void startLocked(boolean root, String cwd, JSONObject args) throws Exception {
        File helper = new File(app.getApplicationInfo().nativeLibraryDir, "libptyexec.so");
        if (helper.isFile() && helper.canExecute()) {
            try {
                startPtyLocked(root, cwd, helper, args);
                return;
            } catch (Exception e) {
                // Native helper refused to start (wrong ABI, SELinux, ...):
                // fall back to the pipe shell instead of leaving no shell.
                cleanupFailedStart();
            }
        }
        startPipeLocked(root, cwd);
    }

    private void cleanupFailedStart() {
        synchronized (lock) {
            Process p = proc;
            proc = null;
            running = false;
            pty = false;
            stdin = null;
            if (p != null) {
                try { p.destroy(); } catch (Exception ignored) {}
            }
            if (pidFile != null) {
                try { pidFile.delete(); } catch (Exception ignored) {}
            }
            history.setLength(0);
        }
    }

    private void startPtyLocked(boolean root, String cwd, File helper, JSONObject args)
            throws Exception {
        int rows = clamp(args.optInt("rows", 40), 5, 300);
        int cols = clamp(args.optInt("cols", 120), 20, 500);
        List<String> cmd = new ArrayList<>();
        cmd.add(helper.getAbsolutePath());
        cmd.add("--rows");
        cmd.add(Integer.toString(rows));
        cmd.add("--cols");
        cmd.add(Integer.toString(cols));
        cmd.add("--cwd");
        cmd.add(cwd);
        cmd.add("--pidfile");
        cmd.add(pidFile.getAbsolutePath());
        if (root) cmd.add("--root");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(new File(cwd));
        pb.redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        env.put("TERM", "dumb");
        env.put("PWD", cwd);
        env.put("HOME", new File("/sdcard").isDirectory() ? "/sdcard" : cwd);
        File tmp = new File(app.getCacheDir(), "tmp");
        if (!tmp.isDirectory()) tmp.mkdirs();
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("PYTHONUNBUFFERED", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        // A tty keeps job control on, so every job gets its own process
        // group; Ctrl+Z/bg then work.  PS1 stays empty because the web UI
        // draws its own prompt and the input line below the output.
        env.put("ENV", writeRc(false).getAbsolutePath());
        proc = pb.start();
        stdin = proc.getOutputStream();
        running = true;
        pty = true;
        history.setLength(0);
        try { Thread.sleep(120); } catch (InterruptedException ignored) {}
        if (!proc.isAlive()) {
            int code = -1;
            try { code = proc.exitValue(); } catch (Exception ignored) {}
            throw new Exception("pty helper exited immediately (" + code + ")");
        }
        pgid = readPid(pidFile, proc);
        if (pgid <= 1) throw new Exception("pty helper did not report a shell pid");
        startReader(proc, id);
        startWaiter(proc, pidFile);
        emit("shell_state", stateJson(true, -1));
    }

    private void startPipeLocked(boolean root, String cwd) throws Exception {
        // setsid makes the shell a session/process-group leader, so
        // Os.kill(-pgid, SIGINT) interrupts the foreground command without
        // signalling the app. `$$` is written first so the group is known
        // even if setsid ever decides to fork.
        String inner = "echo $$ > '" + pidFile.getAbsolutePath().replace("'", "'\\''")
                + "'; exec sh -i";
        ProcessBuilder pb;
        if (root) {
            pb = new ProcessBuilder("setsid", "su", "-c", inner);
        } else {
            pb = new ProcessBuilder("setsid", "sh", "-c", inner);
        }
        pb.directory(new File(cwd));
        pb.redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        env.put("TERM", "dumb");
        env.put("PWD", cwd);
        env.put("HOME", new File("/sdcard").isDirectory() ? "/sdcard" : cwd);
        File tmp = new File(app.getCacheDir(), "tmp");
        if (!tmp.isDirectory()) tmp.mkdirs();
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("PYTHONUNBUFFERED", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        // Without a tty mksh would give jobs their own groups and a signal to
        // the shell's group would never reach `sleep`. `set +m` keeps jobs in
        // the shell's group, the best a pipe can do.
        env.put("ENV", writeRc(true).getAbsolutePath());
        proc = pb.start();
        stdin = proc.getOutputStream();
        running = true;
        pty = false;
        history.setLength(0);

        // Give the shell a moment to fail fast (missing su, bad cwd).
        try { Thread.sleep(120); } catch (InterruptedException ignored) {}
        if (!proc.isAlive()) {
            int code = -1;
            try { code = proc.exitValue(); } catch (Exception ignored) {}
            running = false;
            stdin = null;
            throw new Exception("shell exited immediately (" + code + ")");
        }
        pgid = readPid(pidFile, proc);
        startReader(proc, id);
        startWaiter(proc, pidFile);
        emit("shell_state", stateJson(true, -1));
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private File writeRc(boolean pipeMode) {
        File rc = new File(app.getCacheDir(), "mkshrc");
        try {
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(rc)) {
                String body = pipeMode
                        ? "set +m\nPS1=''\nPS2=''\n"
                        : "PS1=''\nPS2=''\n";
                fo.write(body.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
        return rc;
    }

    private static int readPid(File f, Process p) {
        for (int i = 0; i < 40; i++) {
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
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
        }
        return -1;
    }

    private void startReader(final Process p, final String sid) {
        Thread t = new Thread(() -> {
            InputStream in = p.getInputStream();
            byte[] buf = new byte[8192];
            int carryLen = 0;
            final StringBuilder line = new StringBuilder();
            try {
                int n;
                while ((n = in.read(buf, carryLen, buf.length - carryLen)) > 0) {
                    int total = carryLen + n;
                    int cut = total;
                    // Hold back an incomplete UTF-8 sequence for the next read.
                    int i = total - 1, cont = 0;
                    while (i >= 0 && (buf[i] & 0xC0) == 0x80 && cont < 3) { i--; cont++; }
                    if (i >= 0) {
                        int b = buf[i] & 0xFF;
                        int need = b < 0x80 ? 1 : (b >> 5) == 0x6 ? 2
                                : (b >> 4) == 0xE ? 3 : (b >> 3) == 0x1E ? 4 : 1;
                        if (total - i < need) cut = i;
                    }
                    if (cut > 0) emitFiltered(sid, line,
                            new String(buf, 0, cut, StandardCharsets.UTF_8));
                    carryLen = total - cut;
                    // Keep the held-back bytes at the front of buf for the next read.
                    if (carryLen > 0 && cut > 0) System.arraycopy(buf, cut, buf, 0, carryLen);
                }
                if (carryLen > 0) {
                    emitFiltered(sid, line,
                            new String(buf, 0, carryLen, StandardCharsets.UTF_8));
                }
                if (line.length() > 0) {
                    appendHistory(line.toString());
                    emitText(sid, line.toString());
                }
            } catch (Exception ignored) {
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
        }, "shell-reader-" + sid);
        t.setDaemon(true);
        t.start();
    }

    // mksh prints these when `-i` has no tty; they are not command output.
    private static final String[] SHELL_NOISE = {
            "sh: can't find tty fd",
            "sh: warning: won't have full job control",
    };

    private static boolean noiseLine(String s) {
        for (String noise : SHELL_NOISE) if (s.startsWith(noise)) return true;
        return false;
    }

    private static boolean noisePrefix(String s) {
        for (String noise : SHELL_NOISE) if (noise.startsWith(s)) return true;
        return false;
    }

    /** Emit complete lines, dropping the shell's startup warnings. */
    private void emitFiltered(String sid, StringBuilder line, String text) {
        line.append(text);
        int nl;
        while ((nl = line.indexOf("\n")) >= 0) {
            String one = line.substring(0, nl + 1);
            line.delete(0, nl + 1);
            if (noiseLine(one)) continue;
            appendHistory(one);
            emitText(sid, one);
        }
        // A partial line is shown at once unless it could still become noise.
        if (line.length() > 0 && !noisePrefix(line.toString())) {
            String rest = line.toString();
            line.setLength(0);
            appendHistory(rest);
            emitText(sid, rest);
        }
    }

    private void startWaiter(final Process p, final File pid) {
        Thread t = new Thread(() -> {
            int code = -1;
            try { code = p.waitFor(); } catch (Exception ignored) {}
            boolean wasRunning;
            synchronized (lock) {
                if (proc != p) return;         // a newer session replaced this one
                wasRunning = running;
                running = false;
                stdin = null;
                // Delete only this session's file: a newer session may have
                // replaced the pidFile field while this process was exiting.
                try { pid.delete(); } catch (Exception ignored) {}
            }
            if (wasRunning) emit("shell_state", stateJson(false, code));
        }, "shell-waiter-" + id);
        t.setDaemon(true);
        t.start();
    }

    // ----------------------------------------------------------------- input
    public JSONObject input(JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            boolean eof = args.optBoolean("eof", false);
            byte[] data;
            String text = args.optString("data", "");
            String b64 = args.optString("data_b64", "");
            if (!b64.isEmpty()) data = Crypto.unb64(b64);
            else data = text.getBytes(StandardCharsets.UTF_8);
            OutputStream outStream;
            synchronized (lock) {
                if (!running || stdin == null) throw new Exception("no shell session");
                if (eof) {
                    if (pty) {
                        // On a tty, Ctrl+D is a byte, not a closed pipe: it
                        // ends the current input line and leaves the shell up.
                        outStream = stdin;
                        data = new byte[] { 0x04 };
                    } else {
                        try { stdin.close(); } catch (Exception ignored) {}
                        stdin = null;
                        out.put("ok", true);
                        out.put("eof", true);
                        return out;
                    }
                } else {
                    outStream = stdin;
                }
            }
            // Write outside the lock: a large paste can block on a full pipe.
            if (data.length > 0) {
                outStream.write(data);
                outStream.flush();
            }
            out.put("ok", true);
            out.put("bytes", data.length);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "input failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public JSONObject signal(String name) {
        JSONObject out = new JSONObject();
        try {
            String n = name == null ? "INT" : name.toUpperCase(java.util.Locale.US);
            if (pty) return ptySignal(n, out);
            int sig;
            switch (n) {
                case "INT": case "SIGINT": sig = OsConstants.SIGINT; break;
                case "TERM": case "SIGTERM": sig = OsConstants.SIGTERM; break;
                case "KILL": case "SIGKILL": sig = OsConstants.SIGKILL; break;
                case "HUP": case "SIGHUP": sig = OsConstants.SIGHUP; break;
                case "QUIT": case "SIGQUIT": sig = OsConstants.SIGQUIT; break;
                case "TSTP": case "SIGTSTP": sig = OsConstants.SIGTSTP; break;
                default: throw new Exception("unknown signal: " + n);
            }
            int g;
            synchronized (lock) {
                if (!running) throw new Exception("no shell session");
                g = pgid;
            }
            if (g <= 1) throw new Exception("no process group");
            // `setsid` normally execs in place, so the shell's pid is the
            // group id; `su` may fork, so ask /proc for the real group.
            int group = groupOf(g);
            Os.kill(-group, sig);
            out.put("ok", true);
            out.put("signal", n);
            out.put("pgid", group);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "signal failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * PTY signals.  The kernel line discipline turns ^C/^Z/^\\ into signals
     * for the foreground job, so those are just bytes.  TERM/KILL target the
     * terminal's foreground process group (field 8 of /proc/<pid>/stat), never
     * the shell itself; BG stops that group and lets the shell run `bg`.
     */
    private JSONObject ptySignal(String n, JSONObject out) throws Exception {
        int shellPid;
        OutputStream w;
        synchronized (lock) {
            if (!running || stdin == null) throw new Exception("no shell session");
            shellPid = pgid;
            w = stdin;
        }
        if (shellPid <= 1) throw new Exception("no shell session");
        switch (n) {
            case "INT": case "SIGINT":
                writeAll(w, new byte[] { 0x03 });
                return ok(out, n, "interrupt");
            case "TSTP": case "SIGTSTP":
                writeAll(w, new byte[] { 0x1a });
                return ok(out, n, "suspend");
            case "QUIT": case "SIGQUIT":
                writeAll(w, new byte[] { 0x1c });
                return ok(out, n, "quit");
            case "CONT": case "SIGCONT": {
                int fg = tpgidOf(shellPid);
                if (fg > 1) Os.kill(-fg, OsConstants.SIGCONT);
                return ok(out, n, "continue");
            }
            case "TERM": case "SIGTERM":
            case "KILL": case "SIGKILL": {
                // The click can arrive a few milliseconds before the shell has
                // forked the job; wait briefly for a real foreground group.
                int fg = waitForeground(shellPid, 400);
                if (fg <= 1)
                    throw new Exception("nothing is running in the foreground");
                Os.kill(-fg, n.startsWith("KILL") ? OsConstants.SIGKILL : OsConstants.SIGTERM);
                if (!n.startsWith("KILL")) {
                    // A program that ignores SIGTERM must not keep the shell
                    // blocked forever; escalate after a short grace period.
                    for (int i = 0; i < 20; i++) {
                        if (!groupAlive(fg)) break;
                        try { Thread.sleep(25); } catch (InterruptedException ignored) {}
                    }
                    if (groupAlive(fg)) {
                        try { Os.kill(-fg, OsConstants.SIGKILL); } catch (Exception ignored) {}
                    }
                }
                out.put("ok", true);
                out.put("signal", n);
                out.put("pgid", fg);
                out.put("terminated", true);
                return out;
            }
            case "BG": case "BACKGROUND": {
                int fg = waitForeground(shellPid, 400);
                if (fg <= 1)
                    throw new Exception("nothing is running in the foreground");
                Os.kill(-fg, OsConstants.SIGTSTP);
                boolean stopped = false;
                for (int i = 0; i < 40; i++) {
                    // Job control hands the terminal back to the shell once
                    // the foreground group has stopped.
                    if (tpgidOf(shellPid) == shellPid) { stopped = true; break; }
                    try { Thread.sleep(20); } catch (InterruptedException ignored) {}
                }
                if (!stopped) {
                    try { Os.kill(-fg, OsConstants.SIGCONT); } catch (Exception ignored) {}
                    throw new Exception("the program did not stop; nothing was backgrounded");
                }
                writeAll(w, "bg\r".getBytes(StandardCharsets.UTF_8));
                out.put("ok", true);
                out.put("signal", n);
                out.put("pgid", fg);
                out.put("background", true);
                return out;
            }
            default:
                throw new Exception("unknown signal: " + n);
        }
    }

    private static JSONObject ok(JSONObject o, String n, String what) throws Exception {
        o.put("ok", true);
        o.put("signal", n);
        o.put("action", what);
        return o;
    }

    private static void writeAll(OutputStream w, byte[] b) throws Exception {
        w.write(b);
        w.flush();
    }

    private static boolean groupAlive(int pgid) {
        try {
            Os.kill(-pgid, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Wait up to {@code ms} for a foreground job distinct from the shell.
     * A start click and a stop click can arrive back to back; without this
     * the stop would see the idle shell and refuse to act.
     */
    private static int waitForeground(int shellPid, long ms) {
        long end = System.currentTimeMillis() + ms;
        do {
            int fg = tpgidOf(shellPid);
            if (fg > 1 && fg != shellPid) return fg;
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
        } while (System.currentTimeMillis() < end);
        return -1;
    }

    /** Foreground process group of a terminal (field 8 of /proc/<pid>/stat). */
    static int tpgidOf(int pid) {        try {
            byte[] raw = new byte[512];
            int off = 0, n;
            try (java.io.FileInputStream in =
                         new java.io.FileInputStream("/proc/" + pid + "/stat")) {
                while (off < raw.length && (n = in.read(raw, off, raw.length - off)) > 0) {
                    off += n;
                }
            }
            String s = new String(raw, 0, off, StandardCharsets.UTF_8);
            int rp = s.lastIndexOf(')');
            if (rp > 0) {
                String[] f = s.substring(rp + 1).trim().split("\\s+");
                if (f.length >= 6) {
                    int tpgid = Integer.parseInt(f[5]);
                    if (tpgid > 1) return tpgid;
                }
            }
        } catch (Exception ignored) {}
        return -1;
    }

    public JSONObject close() {
        JSONObject out = new JSONObject();
        synchronized (lock) {
            Process p = proc;
            int g = pgid;
            proc = null;
            running = false;
            pty = false;
            stdin = null;
            pgid = -1;
            if (p != null) {
                if (g > 1) {
                    try { Os.kill(-groupOf(g), OsConstants.SIGKILL); } catch (Exception ignored) {}
                }
                try { p.destroy(); } catch (Exception ignored) {}
                try { p.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
                try { p.getInputStream().close(); } catch (Exception ignored) {}
            }
            if (pidFile != null) {
                try { pidFile.delete(); } catch (Exception ignored) {}
                pidFile = null;
            }
            history.setLength(0);
        }
        try { out.put("ok", true); } catch (Exception ignored) {}
        return out;
    }

    public void shutdown() {
        close();
    }

    public JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            synchronized (lock) {
                o.put("ok", true);
                o.put("running", running);
                o.put("session", id);
                o.put("pid", pgid);
                o.put("pty", pty);
                if (pty && running) o.put("fg", tpgidOf(pgid));
            }
        } catch (Exception ignored) {}
        return o;
    }

    // --------------------------------------------------------------- helpers
    /** Process-group id of a pid from /proc/<pid>/stat (field 5). */
    static int groupOf(int pid) {
        try {
            byte[] raw = new byte[512];
            int off = 0, n;
            try (java.io.FileInputStream in =
                         new java.io.FileInputStream("/proc/" + pid + "/stat")) {
                while (off < raw.length && (n = in.read(raw, off, raw.length - off)) > 0) {
                    off += n;
                }
            }
            String s = new String(raw, 0, off, StandardCharsets.UTF_8);
            int rp = s.lastIndexOf(')');
            if (rp > 0) {
                String[] f = s.substring(rp + 1).trim().split("\\s+");
                if (f.length >= 3) {
                    int pgrp = Integer.parseInt(f[2]);
                    if (pgrp > 1) return pgrp;
                }
            }
        } catch (Exception ignored) {}
        return pid;
    }

    private JSONObject stateJson(boolean on, int exit) {
        JSONObject d = new JSONObject();
        try {
            d.put("session", id);
            d.put("on", on);
            if (!on) d.put("exit", exit);
        } catch (Exception ignored) {}
        return d;
    }

    private void emitText(String sid, String text) {
        JSONObject d = new JSONObject();
        try {
            d.put("session", sid);
            d.put("text", text);
        } catch (Exception ignored) {}
        emit("shell", d);
    }

    private void emit(String event, JSONObject data) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "event");
            o.put("event", event);
            o.put("data", data);
            link.sendJson(o);
        } catch (Exception ignored) {}
    }

    private String historySnapshot() {
        synchronized (lock) {
            return history.toString();
        }
    }

    private void appendHistory(String text) {
        synchronized (lock) {
            history.append(text);
            if (history.length() > HISTORY_MAX) {
                int cut = history.length() - HISTORY_MAX;
                int nl = history.indexOf("\n", cut);
                history.delete(0, nl >= 0 ? nl + 1 : cut);
            }
        }
    }
}
