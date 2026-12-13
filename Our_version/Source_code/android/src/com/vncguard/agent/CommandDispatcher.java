package com.vncguard.agent;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Executes controller commands on a bounded worker pool, one dispatcher per Link. */
public final class CommandDispatcher {
    private static final int WORKERS = 12;

    private final AgentService service;
    private final Context app;
    private final Link link;
    private final TransferManager transfers;
    private final ShellSession shell;
    private final ExecutorService pool = Executors.newFixedThreadPool(WORKERS, r -> {
        Thread t = new Thread(r, "cmd");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private static final class Job {
        final String id;
        final AtomicBoolean canceled = new AtomicBoolean(false);
        final AtomicLong output = new AtomicLong();
        Job(String id) { this.id = id; }
    }

    public CommandDispatcher(AgentService service, Link link) {
        this.service = service;
        this.app = service.getApplicationContext();
        this.link = link;
        this.transfers = new TransferManager(app, link);
        this.shell = new ShellSession(service, link);
    }

    public Link link() { return link; }

    // ------------------------------------------------------------------ intake
    public void onJson(JSONObject o) {
        if (o == null) return;
        String t = o.optString("t");
        if ("ping".equals(t)) {
            try {
                JSONObject p = new JSONObject();
                p.put("t", "pong");
                p.put("ts", o.optLong("ts", System.currentTimeMillis()));
                link.sendJson(p);
            } catch (Exception ignored) {}
            return;
        }
        if ("pong".equals(t)) return;
        if ("ack".equals(t) || "file_done".equals(t) || "file_error".equals(t)) {
            transfers.onJson(o);
            if ("file_error".equals(t)) Logx.w("Dispatcher", "transfer error: " + o.optString("error"));
            return;
        }
        String cmd = o.optString("cmd");
        if (cmd.isEmpty()) return;
        JSONObject args = o.optJSONObject("args");
        if (args == null) args = new JSONObject();
        String id = o.optString("id");
        if (id.isEmpty()) id = "req-" + UUID.randomUUID().toString().substring(0, 8);

        // Fast path: no worker needed.
        try {
            switch (cmd) {
                case "screen_ack":
                    service.screen().ack(link, args.optLong("seq", 0));
                    return;
                case "file_put":
                    ok(id, transfers.beginUpload(args));
                    return;
                case "file_get":
                    ok(id, transfers.beginDownload(id, args));
                    return;
                case "file_end":
                    ok(id, transfers.endUpload(args.optString("tid", id), args));
                    return;
                case "file_cancel":
                    transfers.cancel(args.optString("tid", id));
                    ok(id, new JSONObject().put("ok", true));
                    return;
                case "cancel": {
                    Job j = jobs.get(args.optString("id", ""));
                    if (j != null) j.canceled.set(true);
                    ok(id, new JSONObject().put("ok", j != null));
                    return;
                }
                case "ping":
                    ok(id, new JSONObject().put("pong", true).put("ts", System.currentTimeMillis()));
                    return;
                // The interactive terminal must answer instantly even while
                // long commands occupy the worker pool.
                case "shell_open":
                    shellReply(id, shell.open(args));
                    return;
                case "shell_input":
                    shellReply(id, shell.input(args));
                    return;
                case "shell_signal":
                    shellReply(id, shell.signal(args.optString("signal", "INT")));
                    return;
                case "shell_close":
                    shellReply(id, shell.close());
                    return;
                case "shell_status":
                    shellReply(id, shell.status());
                    return;
                default:
                    break;
            }
        } catch (Exception e) {
            err(id, e.getMessage());
            return;
        }

        if (jobs.containsKey(id)) { err(id, "duplicate request id"); return; }
        final String reqId = id;
        final JSONObject reqArgs = args;
        Job job = new Job(reqId);
        jobs.put(reqId, job);
        try {
            pool.execute(() -> {
                try {
                    JSONObject result = execute(cmd, reqArgs, job, reqId);
                    if (!job.canceled.get()) done(reqId, result.optBoolean("ok", true), result);
                    else done(reqId, false, result.put("canceled", true));
                } catch (Exception e) {
                    Logx.e("Dispatcher", cmd + " failed", e);
                    err(reqId, e.getMessage() == null ? "command failed" : e.getMessage());
                } finally {
                    jobs.remove(reqId);
                }
            });
        } catch (RejectedExecutionException e) {
            jobs.remove(id);
            err(id, "busy: too many concurrent commands");
        }
    }

    public void onBinary(int type, byte[] data) {
        if (type == Wire.T_FILE_UP) transfers.onChunk(type, data);
    }

    public void shutdown() {
        for (Job j : jobs.values()) j.canceled.set(true);
        jobs.clear();
        try { shell.shutdown(); } catch (Exception ignored) {}
        transfers.shutdown();
        pool.shutdownNow();
    }

    // --------------------------------------------------------------- responses
    private void ok(String id, JSONObject data) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ok", true);
            if (data != null) o.put("data", data);
            link.sendJson(o);
        } catch (Exception ignored) {}
    }

    private void err(String id, String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ok", false);
            o.put("error", message == null ? "error" : message);
            link.sendJson(o);
        } catch (Exception ignored) {}
    }

    /** Shell-session replies carry their own ok flag; surface failures as
     *  protocol errors so the controller and browser actually see them. */
    private void shellReply(String id, JSONObject r) {
        if (r != null && r.optBoolean("ok", false)) ok(id, r);
        else err(id, r == null ? "shell failed" : r.optString("error", "shell failed"));
    }

    private void done(String id, boolean success, JSONObject data) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ok", success);
            o.put("done", true);
            if (data != null) o.put("data", data);
            link.sendJson(o);
        } catch (Exception ignored) {}
    }

    private void stream(String id, String name, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ok", true);
            o.put("stream", name);
            o.put("data", text);
            link.sendJson(o);
        } catch (Exception ignored) {}
    }

    /**
     * Run a feature that needs a foreground-service type bit (Android 14+
     * blocks background camera/location unless the type is active).
     */
    private JSONObject withForegroundType(int type, Callable<JSONObject> work) throws Exception {
        AgentService svc = AgentService.get();
        if (svc != null) svc.addForegroundType(type);
        try {
            return work.call();
        } finally {
            if (svc != null) svc.removeForegroundType(type);
        }
    }

    /**
     * mic-video-live / mic-video-record: camera-render + microphone at the
     * same time. Live returns immediately; record blocks for the requested
     * seconds, then returns the WAV path for the controller to download.
     */
    private JSONObject micVideo(Link link, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        double seconds = args.optDouble("seconds", 0);
        service.screen().stopAll();
        service.screen().stopRenderAll();
        if (seconds > 0) {
            // A real video: MediaRecorder owns the camera and the microphone.
            service.camera().stopAll();
            service.mic().stopAll();
            return service.av().record(link, args);
        }
        JSONObject cam = service.camera().start(link, args);
        if (!cam.optBoolean("ok", true)) return cam;
        JSONObject mic = service.mic().startLive(link, args);
        if (!mic.optBoolean("ok", true)) {
            service.camera().stop(link);
            return mic;
        }
        out.put("ok", true);
        out.put("live", true);
        out.put("camera", cam);
        out.put("audio", mic);
        return out;
    }

    private JSONObject micRecord(JSONObject args) throws Exception {
        double seconds = args.optDouble("seconds", 5);
        MicCapture.RecordJob job = service.mic().beginRecord(seconds);
        return job.await((long) (seconds * 1000) + 20000);
    }

    // ---------------------------------------------------------------- commands
    private JSONObject execute(String cmd, JSONObject args, Job job, String id) throws Exception {
        switch (cmd) {
            case "info": return DeviceInfo.json(app);
            case "log": return new JSONObject().put("log", Logx.dump());
            case "shell":
            case "exec": return shell(args, job, id);
            case "upex": return upex(args, job, id);
            case "screen_start": service.camera().stopAll(); return service.screen().start(link, args);
            case "screen_stop": service.screen().stop(link); return new JSONObject().put("ok", true);
            case "render_start":
                service.camera().stopAll();
                return service.screen().startRender(link, args);
            case "render_stop": return service.screen().stopRender(link);
            case "camera_render_start":
            case "camera-render":
                service.screen().stopAll();
                service.screen().stopRenderAll();
                return service.camera().start(link, args);
            case "camera_render_stop":
            case "camera-renderstop": return service.camera().stop(link);
            case "mic_live_start": return service.mic().startLive(link, args);
            case "mic_stop": service.mic().stop(link); return new JSONObject().put("ok", true);
            case "mic_record": return micRecord(args);
            case "mic_video_start":
            case "mic_video_record": return micVideo(link, args);
            case "mic_video_stop":
                service.av().stop();
                service.camera().stop(link);
                service.mic().stopAll();
                return new JSONObject().put("ok", true);
            case "file_search": return FileSearch.search(app,
                    args.optString("root", ""), args.optString("query", ""),
                    args.optBoolean("content", false), args.optInt("limit", 300),
                    args.optBoolean("ignore_case", true), args.optInt("max_size", 0));
            case "screen_info": return service.screen().info();
            case "screenshot": return service.screen().screenshot(args.optInt("quality", 70));
            case "camera": return withForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
                    () -> CameraCapture.capture(app, args.optString("facing", "back"), args.optInt("quality", 80)));
            case "file_list": return FileManager.list(app, args.optString("path", ""), args.optInt("limit", 1000));
            case "file_stat": return FileManager.stat(app, args.optString("path", ""));
            case "file_read": return fileRead(args);
            case "file_write": return fileWrite(args);
            case "file_delete": return FileManager.delete(app, args.optString("path", ""), args.optBoolean("recursive", false), args.optBoolean("confirm", false));
            case "file_mkdir": return FileManager.mkdirs(app, args.optString("path", ""));
            case "file_zip": return FileManager.zip(app, args.optString("path", ""),
                    args.optString("dest", ""));
            case "file_rename": return FileManager.rename(app, args.optString("from", ""), args.optString("to", ""));
            case "sms": return SmsStore.list(app, args.optInt("limit", 100), args.optInt("offset", 0), args.optString("box", "all"));
            case "sms_send": return SmsStore.send(app, args.optString("to", ""), args.optString("body", ""));
            case "sms_unread": return new JSONObject().put("ok", true).put("unread", SmsStore.unread(app));
            case "contacts": return ContactsStore.list(app, args.optInt("limit", 200), args.optInt("offset", 0), args.optString("query", ""));
            case "calls": return CallLogStore.list(app, args.optInt("limit", 100), args.optInt("offset", 0));
            case "notifications": {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("notifications", NotificationWatcher.snapshot(args.optInt("limit", 100)));
                return o;
            }
            case "notification_dismiss": {
                boolean ok = NotificationWatcher.dismiss(args.optString("key", ""));
                return new JSONObject().put("ok", ok);
            }
            case "location": return withForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                    () -> LocationService.get(app, args.optInt("timeout", 20)));
            case "location_status": return LocationService.status(app);
            case "apps": return AppManager.list(app, args.optInt("limit", 2000), args.optBoolean("icons", false));
            case "app_details": return AppManager.details(app, args.optString("package", ""));
            case "app_install": return AppManager.install(app, args.optString("path", ""));
            case "app_uninstall": return AppManager.uninstall(app, args.optString("package", ""));
            case "app_open": return AppManager.open(app, args.optString("package", ""));
            case "app_force_stop": return AppManager.forceStop(app, args.optString("package", ""));
            case "app_enable": return AppManager.setEnabled(app, args.optString("package", ""), true);
            case "app_disable": return AppManager.setEnabled(app, args.optString("package", ""), false);
            case "input": return input(args);
            case "clipboard_get": return InputController.clipboardGet(app);
            case "clipboard_set": return InputController.clipboardSet(app, args.optString("text", ""));
            case "open_url": return openUrl(args);
            case "toast": InputController.toast(app, args.optString("text", "")); return new JSONObject().put("ok", true);
            case "vibrate": return vibrate(args);
            case "volume": return volume(args);
            case "brightness": return brightness(args);
            case "lock": return DeviceAdminController.lock(app);
            case "wipe": return DeviceAdminController.wipe(app, args.optString("confirm", ""));
            case "reboot": return DeviceAdminController.reboot(app);
            case "camera_disabled": return DeviceAdminController.setCameraDisabled(app, args.optBoolean("disabled", true));
            case "uninstall_blocked": return DeviceAdminController.setUninstallBlocked(app, args.optBoolean("blocked", true));
            case "admin_status": return DeviceAdminController.status(app);
            case "add_admin": return addAdmin();
            case "servers": return servers();
            case "server_add": return serverAdd(args);
            case "server_remove": return serverRemove(args);
            case "server_toggle": return serverToggle(args);
            case "password": return password(args);
            case "icon": return icon(args);
            case "stealth": return stealth(args);
            case "guard": return guard(args);
            case "restart": restartLater(); return new JSONObject().put("ok", true);
            case "stop": stopLater(); return new JSONObject().put("ok", true);
            case "permissions": return Perms.json(app);
            case "open_settings": return openSettings(args);
            case "ime_text": {
                RemoteImeService ime = RemoteImeService.get();
                boolean ok = ime != null && ime.commit(args.optString("text", ""));
                return new JSONObject().put("ok", ok).put("error", ok ? "" : "remote keyboard not selected");
            }
            case "ime_key": {
                RemoteImeService ime = RemoteImeService.get();
                int code = args.optInt("code", -1);
                boolean ok = ime != null && code >= 0 && ime.sendKey(code);
                return new JSONObject().put("ok", ok);
            }
            case "wake": return InputController.wake(app);
            case "find": return find(args);
            case "find_stop": return FindDevice.stop();
            case "notification_send": {
                Stealth.alert(app, args.optString("title", "VNC Guard"), args.optString("text", ""), Stealth.openIntent(app, 3));
                return new JSONObject().put("ok", true);
            }
            case "device_owner": {
                JSONObject o = DeviceAdminController.status(app);
                o.put("ok", true);
                o.put("instructions", DeviceAdminController.deviceOwnerInstructions());
                return o;
            }
            case "device_owner_set": return DeviceAdminController.setDeviceOwner(app);
            case "device_owner_clear": return DeviceAdminController.clearDeviceOwner(app);
            case "battery": {
                JSONObject all = DeviceInfo.json(app);
                JSONObject o = all.optJSONObject("battery");
                return o == null ? new JSONObject().put("ok", false) : new JSONObject().put("ok", true).put("battery", o);
            }
            case "wifi": return wifi(args);
            case "mobile_data": return mobileData(args);
            case "logcat": {
                String out = ShellRunner.simple("logcat -d -t 300", args.optBoolean("root", false), 20);
                return new JSONObject().put("ok", true).put("output", out);
            }
            case "settings_get": {
                String ns = args.optString("namespace", "system");
                String key = args.optString("key", "");
                String val = Settings.System.getString(app.getContentResolver(), key);
                if ("secure".equals(ns)) val = Settings.Secure.getString(app.getContentResolver(), key);
                else if ("global".equals(ns)) val = Settings.Global.getString(app.getContentResolver(), key);
                return new JSONObject().put("ok", true).put("value", val == null ? "" : val);
            }
            case "ping2": return new JSONObject().put("ok", true).put("ts", System.currentTimeMillis());
            default: throw new Exception("unknown command: " + cmd);
        }
    }

    // ------------------------------------------------------------------- shell
    private JSONObject shell(JSONObject args, Job job, String id) {
        String command = args.optString("command", args.optString("cmd", ""));
        boolean root = args.optBoolean("root", false);
        int timeout = Math.max(1, Math.min(args.optInt("timeout", 120), 3600));
        File cwd = null;
        String c = args.optString("cwd", "");
        if (!c.isEmpty()) {
            try { cwd = FileManager.resolve(app, c, false); } catch (Exception ignored) {}
        }
        ShellRunner.Result r = ShellRunner.run(command, root, timeout, cwd,
                new File(app.getCacheDir(), "tmp"), new ShellRunner.Emitter() {
            @Override public void out(String stream, String text) {
                if (job.output.addAndGet(text.length()) > 8 * 1024 * 1024) {
                    job.canceled.set(true);
                    return;
                }
                stream(id, stream, text);
            }
            @Override public boolean canceled() { return job.canceled.get(); }
        });
        JSONObject o = new JSONObject();
        try {
            o.put("ok", r.error == null || r.error.isEmpty());
            o.put("exit", r.exit);
            o.put("timeout", r.timeout);
            o.put("canceled", r.canceled);
            if (r.error != null && !r.error.isEmpty()) o.put("error", r.error);
        } catch (Exception ignored) {}
        return o;
    }

    private JSONObject upex(JSONObject args, Job job, String id) {
        JSONObject o = new JSONObject();
        try {
            String path = args.optString("path", "");
            File src = FileManager.resolve(app, path, false);
            if (!src.isFile()) throw new Exception("file not found");
            if (src.getName().toLowerCase(Locale.US).endsWith(".apk")) {
                return AppManager.install(app, src.getAbsolutePath());
            }
            File dir = new File(app.getFilesDir(), "upex");
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("cannot create upex dir");
            String safe = src.getName().replaceAll("[^A-Za-z0-9._-]", "_");
            if (safe.isEmpty()) safe = "payload";
            File dst = new File(dir, safe);
            copy(src, dst);
            ShellRunner.simple("chmod 700 '" + dst.getAbsolutePath().replace("'", "'\\''") + "'", false, 10);
            String extra = args.optString("args", "");
            String lower = safe.toLowerCase(Locale.US);
            String command;
            if (lower.endsWith(".sh")) command = "sh '" + dst.getAbsolutePath().replace("'", "'\\''") + "' " + extra;
            else if (lower.endsWith(".py")) command = "python3 '" + dst.getAbsolutePath().replace("'", "'\\''") + "' " + extra;
            else if (lower.endsWith(".js")) command = "node '" + dst.getAbsolutePath().replace("'", "'\\''") + "' " + extra;
            else command = "'" + dst.getAbsolutePath().replace("'", "'\\''") + "' " + extra;
            boolean root = args.optBoolean("root", false);
            int timeout = Math.max(1, Math.min(args.optInt("timeout", 300), 3600));
            ShellRunner.Result r = ShellRunner.run(command, root, timeout, dir, new ShellRunner.Emitter() {
                @Override public void out(String stream, String text) {
                    if (job.output.addAndGet(text.length()) > 8 * 1024 * 1024) {
                        job.canceled.set(true);
                        return;
                    }
                    stream(id, stream, text);
                }
                @Override public boolean canceled() { return job.canceled.get(); }
            });
            o.put("ok", r.error == null || r.error.isEmpty());
            o.put("exit", r.exit);
            o.put("timeout", r.timeout);
            o.put("canceled", r.canceled);
            o.put("path", dst.getAbsolutePath());
            if (r.error != null && !r.error.isEmpty()) o.put("error", r.error);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static void copy(File from, File to) throws Exception {
        try (java.io.InputStream in = new java.io.FileInputStream(from);
             java.io.OutputStream out = new java.io.FileOutputStream(to)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    // ------------------------------------------------------------------- files
    private JSONObject fileRead(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String path = args.optString("path", "");
            long offset = Math.max(0, args.optLong("offset", 0));
            int length = Math.max(1, Math.min(args.optInt("length", 256 * 1024), 4 * 1024 * 1024));
            File f = FileManager.resolve(app, path, false);
            if (!f.isFile()) throw new Exception("not a file");
            if (offset > f.length()) offset = f.length();
            byte[] data = FileManager.read(app, path, offset, length);
            o.put("ok", true);
            o.put("path", f.getAbsolutePath());
            o.put("offset", offset);
            o.put("length", data.length);
            o.put("size", f.length());
            o.put("data_b64", Crypto.b64(data));
            o.put("eof", offset + data.length >= f.length());
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject fileWrite(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String path = args.optString("path", "");
            long offset = Math.max(0, args.optLong("offset", 0));
            byte[] data = Crypto.unb64(args.optString("data_b64", ""));
            if (data.length > 4 * 1024 * 1024) throw new Exception("chunk too large");
            FileManager.writeChunk(app, path, offset, data);
            File f = FileManager.resolve(app, path, false);
            o.put("ok", true);
            o.put("written", data.length);
            o.put("offset", offset);
            o.put("size", f.length());
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    // ------------------------------------------------------------------- input
    private JSONObject input(JSONObject args) {
        String action = args.optString("action", "");
        boolean normalized = args.optBoolean("normalized", true);
        switch (action) {
            case "tap":
                return InputController.tap(app, (float) args.optDouble("x", 0), (float) args.optDouble("y", 0),
                        args.optInt("duration", 80), normalized);
            case "swipe":
                return InputController.swipe(app, (float) args.optDouble("x1", 0), (float) args.optDouble("y1", 0),
                        (float) args.optDouble("x2", 0), (float) args.optDouble("y2", 0),
                        args.optInt("duration", 250), normalized);
            case "pinch":
                return InputController.pinch(app, (float) args.optDouble("cx", 0.5), (float) args.optDouble("cy", 0.5),
                        (float) args.optDouble("start", 0.2), (float) args.optDouble("end", 0.05),
                        args.optInt("duration", 300), normalized);
            case "scroll":
                return InputController.scroll(app, (float) args.optDouble("dx", 0), (float) args.optDouble("dy", -0.3),
                        args.optInt("duration", 250), normalized);
            case "key":
                return InputController.key(app, args.optString("name", ""));
            case "text":
                return InputController.text(app, args.optString("text", ""));
            case "insert":
                return InputController.insert(app, args.optString("text", ""));
            case "wake":
                return InputController.wake(app);
            default: {
                JSONObject o = new JSONObject();
                try { o.put("ok", false); o.put("error", "unknown input action"); } catch (Exception ignored) {}
                return o;
            }
        }
    }

    // -------------------------------------------------------------------- misc
    private JSONObject openUrl(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String url = args.optString("url", "");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject vibrate(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
            int ms = Math.max(50, Math.min(args.optInt("ms", 800), 10000));
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(ms);
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject volume(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            String streamName = args.optString("stream", "music");
            int stream = AudioManager.STREAM_MUSIC;
            if ("ring".equals(streamName)) stream = AudioManager.STREAM_RING;
            else if ("alarm".equals(streamName)) stream = AudioManager.STREAM_ALARM;
            else if ("call".equals(streamName)) stream = AudioManager.STREAM_VOICE_CALL;
            if (args.has("level")) {
                int max = am.getStreamMaxVolume(stream);
                int level = Math.max(0, Math.min(args.optInt("level", 0), max));
                am.setStreamVolume(stream, level, 0);
            } else if (args.has("direction")) {
                int dir = "up".equals(args.optString("direction")) ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
                am.adjustStreamVolume(stream, dir, AudioManager.FLAG_SHOW_UI);
            }
            o.put("ok", true);
            o.put("level", am.getStreamVolume(stream));
            o.put("max", am.getStreamMaxVolume(stream));
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject brightness(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(app)) {
                throw new Exception("grant 'Modify system settings' to VNC Guard");
            }
            int v = Math.max(1, Math.min(args.optInt("value", 128), 255));
            Settings.System.putInt(app.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(app.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, v);
            o.put("ok", true);
            o.put("value", v);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject addAdmin() {
        JSONObject o = new JSONObject();
        try {
            app.startActivity(DeviceAdminController.addAdminIntent(app));
            o.put("ok", true);
            o.put("note", "confirm device admin on the device");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject find(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            // seconds = 0 means "until find_stop" (capped at 24 hours).
            int secs = args.optInt("seconds", 10);
            secs = Math.max(0, Math.min(secs, 86400));
            JSONObject snd = FindDevice.start(app, secs);
            o.put("ok", snd.optBoolean("ok", true));
            if (snd.has("error")) o.put("error", snd.optString("error"));
            o.put("seconds", secs);
            o.put("until_stopped", secs == 0);
            o.put("sound", snd);
            try {
                o.put("location", LocationService.get(app, 10));
            } catch (Exception ignored) {
                // The siren is already ringing; a missing fix is not a failure.
            }
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject wifi(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            WifiManager wm = (WifiManager) app.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            String action = args.optString("action", "status");
            if ("on".equals(action) || "off".equals(action)) {
                if (Root.hasRoot()) {
                    o.put("output", ShellRunner.simple("svc wifi " + action, true, 20));
                    o.put("ok", true);
                    o.put("method", "root");
                } else {
                    o.put("ok", false);
                    o.put("error", "Android 10+ needs root to toggle Wi-Fi");
                }
            } else {
                o.put("ok", true);
                o.put("enabled", wm != null && wm.isWifiEnabled());
                if (wm != null) {
                    try {
                        o.put("ssid", wm.getConnectionInfo() == null ? "" : String.valueOf(wm.getConnectionInfo().getSSID()));
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject mobileData(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String action = args.optString("action", "status");
            if (("on".equals(action) || "off".equals(action)) && Root.hasRoot()) {
                o.put("output", ShellRunner.simple("svc data " + action, true, 20));
                o.put("ok", true);
                o.put("method", "root");
            } else if ("on".equals(action) || "off".equals(action)) {
                o.put("ok", false);
                o.put("error", "mobile data toggle needs root");
            } else {
                o.put("ok", true);
                o.put("note", "use action=on/off with root");
            }
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    // ------------------------------------------------------------------ servers
    private JSONObject servers() {
        JSONObject o = new JSONObject();
        try {
            JSONArray a = new JSONArray();
            Config cfg = Config.get(app);
            List<Config.Server> all = cfg.servers();
            LinkManager lm = LinkManager.get();
            for (Config.Server s : all) {
                JSONObject e = s.toJson();
                Link l = lm == null ? null : lm.link(s.id);
                if (l != null) {
                    e.put("state", l.state().name().toLowerCase(Locale.US));
                    e.put("session", l.session());
                    e.put("error", l.lastError());
                } else {
                    e.put("state", s.enabled ? "not_started" : "disabled");
                }
                a.put(e);
            }
            o.put("ok", true);
            o.put("servers", a);
            o.put("max", 5);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject serverAdd(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            Config.Server s = Config.parseServer(args.optString("type", "https"), args.optString("host", ""),
                    args.optString("port", ""), args.optString("pin", ""), args.optBoolean("insecure", false));
            if (s == null) throw new Exception("invalid host/port");
            if (args.has("name")) s.name = args.optString("name");
            String error = Config.get(app).addServer(s);
            if (error != null) throw new Exception(error);
            LinkManager lm = LinkManager.get();
            if (lm != null) lm.addAndStart(s);
            o.put("ok", true);
            o.put("server", s.toJson());
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject serverRemove(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String id = args.optString("id", "");
            Config.get(app).removeServer(id);
            LinkManager lm = LinkManager.get();
            if (lm != null) lm.remove(id);
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject serverToggle(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String id = args.optString("id", "");
            boolean enabled = args.optBoolean("enabled", true);
            Config cfg = Config.get(app);
            Config.Server s = cfg.server(id);
            if (s == null) throw new Exception("unknown server");
            s.enabled = enabled;
            cfg.updateServer(s);
            LinkManager lm = LinkManager.get();
            if (lm != null) {
                lm.remove(id);
                if (enabled) lm.addAndStart(s);
            }
            o.put("ok", true);
            o.put("enabled", enabled);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject password(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String oldPw = args.optString("old", "");
            String newPw = args.optString("new", "");
            if (newPw.length() < 4) throw new Exception("new password must be at least 4 characters");
            if (!Config.get(app).changePassword(oldPw, newPw)) throw new Exception("old password is wrong");
            o.put("ok", true);
            o.put("note", "update the controller password too; links will reconnect");
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                LinkManager lm = LinkManager.get();
                if (lm != null) lm.reload();
            }, 800);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject icon(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            boolean hidden = args.optBoolean("hidden", true);
            Stealth.setIconHidden(app, hidden);
            o.put("ok", true);
            o.put("hidden", hidden);
            if (hidden) o.put("note", "dial *#*#8422#*#* or tap the notification to open");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject stealth(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            boolean on = args.optBoolean("enabled", true);
            Config.get(app).setStealth(on);
            service.refreshNotification();
            o.put("ok", true);
            o.put("stealth", on);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject guard(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            boolean on = args.optBoolean("enabled", true);
            Config.get(app).setGuardEnabled(on);
            o.put("ok", true);
            o.put("enabled", on);
            if (on && !DeviceInfo.accessibilityEnabled(app)) {
                o.put("warning", "enable the VNC Guard accessibility service for the uninstall guard");
            }
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private void restartLater() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> service.restartAgent(), 700);
    }

    private void stopLater() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> service.stopAgent(), 700);
    }

    private JSONObject openSettings(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String what = args.optString("what", "app");
            Intent i;
            switch (what) {
                case "accessibility": i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS); break;
                case "notification_access": i = new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"); break;
                case "location": i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS); break;
                case "battery": i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); break;
                case "overlay": i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + app.getPackageName())); break;
                case "all_files": i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + app.getPackageName())); break;
                case "install": i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.getPackageName())); break;
                case "usage": i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS); break;
                case "wifi": i = new Intent(Settings.ACTION_WIFI_SETTINGS); break;
                case "device_admin": i = DeviceAdminController.addAdminIntent(app); break;
                case "write_settings": i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + app.getPackageName())); break;
                // MIUI/HyperOS screens (component names verified on-device;
                // on other OEMs these intents simply fail and the caller
                // falls back to app settings below).
                case "xiaomi_autostart": i = new Intent().setComponent(new android.content.ComponentName(
                        "com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
                        .putExtra("source_app", app.getPackageName()); break;
                case "xiaomi_battery": i = new Intent().setComponent(new android.content.ComponentName(
                        "com.miui.securitycenter", "com.miui.powercenter.PowerSettings")); break;
                default: i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.getPackageName())); break;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
            o.put("ok", true);
            o.put("what", what);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }
}
