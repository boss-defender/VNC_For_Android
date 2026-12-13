package com.vncguard.agent;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Foreground agent: owns links, dispatchers, screen streaming and watchers. */
public final class AgentService extends Service implements Link.Listener {
    public static final String ACTION_START = "com.vncguard.agent.START";
    public static final String ACTION_STOP = "com.vncguard.agent.STOP";
    public static final String ACTION_RESTART = "com.vncguard.agent.RESTART";
    public static final String ACTION_SCREEN_READY = "com.vncguard.agent.SCREEN_READY";
    /** Periodic alarm: restarts the service if the process was killed. */
    public static final String ACTION_WATCHDOG = "com.vncguard.agent.WATCHDOG";
    private static final long WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L;

    private static volatile AgentService INSTANCE;

    private final Map<String, CommandDispatcher> dispatchers = new ConcurrentHashMap<>();
    private ScreenStreamer screen;
    private CameraRender camera;
    private MicCapture mic;
    private AvRecorder av;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private SmsStore.Observer smsObserver;
    private Handler handler;
    private ConnectivityManager.NetworkCallback networkCallback;
    private int foregroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
    /** Active FGS type bits; Android 14+ requires the matching type per feature.
     *  Reference-counted per type: camera/screen/mic/location features can
     *  overlap, and one feature finishing must not drop a type another
     *  feature is still using (the old bit-clear version could). */
    private final java.util.Map<Integer, Integer> fgsCounts = new java.util.HashMap<>();
    private int fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
    /** Held while a consent/render flow needs the display on (see wakeScreen). */
    private PowerManager.WakeLock brightWake;

    private final Runnable networkReload = () -> {
        LinkManager lm = LinkManager.get();
        // Only kick a reconnect when nothing is up; a working link means the
        // network is fine and must not be torn down by a Wi-Fi/cell flap.
        if (lm != null && lm.readyCount() == 0) lm.reload();
    };

    private boolean guardWarned;
    /** The guard is a no-op if the accessibility service is not connected. */
    private void guardCheck() {
        try {
            boolean off = Config.get(this).guardEnabled() && !GuardAccessibilityService.isRunning();
            if (off && !guardWarned) {
                guardWarned = true;
                Stealth.alert(this, "Uninstall protection is OFF",
                        "Tap to re-enable the VNC Guard accessibility service",
                        Stealth.openIntent(this, 7));
            } else if (!off) {
                guardWarned = false;
            }
        } catch (Exception ignored) {}
        if (handler != null) handler.postDelayed(this::guardCheck, 60 * 1000L);
    }

    public static AgentService get() { return INSTANCE; }

    @Override public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        handler = new Handler(Looper.getMainLooper());
        Stealth.ensureChannels(this);
        startForegroundCompat();
        acquireLocks();
        screen = new ScreenStreamer(this);
        camera = new CameraRender(this);
        mic = new MicCapture(this);
        LinkManager.init(this, this);
        startLinksIfConfigured();
        registerNetworkCallback();
        scheduleWatchdog(this);
        handler.postDelayed(this::guardCheck, 5000);
        startSmsObserver();
        Logx.d("Service", "created");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopAgent();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            restartLinks();
            return START_STICKY;
        }
        if (ACTION_SCREEN_READY.equals(action)) {
            // A screen_start that was waiting for consent can now run.
            try { if (screen != null) screen.onConsentReady(); } catch (Exception ignored) {}
            broadcastEvent("screen_ready", new JSONObject());
            refreshNotification();
            return START_STICKY;
        }
        // Keep the foreground notification current even when the system
        // recreates the service with a null intent.
        startForegroundCompat();
        startLinksIfConfigured();
        refreshNotification();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        Logx.d("Service", "destroy");
        try { if (smsObserver != null) smsObserver.stop(); } catch (Exception ignored) {}
        try {
            if (networkCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {}
        networkCallback = null;
        if (handler != null) handler.removeCallbacks(networkReload);
        for (CommandDispatcher d : dispatchers.values()) {
            try { d.shutdown(); } catch (Exception ignored) {}
        }
        dispatchers.clear();
        try { if (screen != null) screen.stopAll(); } catch (Exception ignored) {}
        try { if (camera != null) camera.stopAll(); } catch (Exception ignored) {}
        try { if (mic != null) mic.stopAll(); } catch (Exception ignored) {}
        try { if (av != null) av.shutdown(); } catch (Exception ignored) {}
        LinkManager lm = LinkManager.get();
        if (lm != null) lm.stopAll();
        releaseLocks();
        try { if (brightWake != null && brightWake.isHeld()) brightWake.release(); } catch (Exception ignored) {}
        brightWake = null;
        if (INSTANCE == this) INSTANCE = null;
        super.onDestroy();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        scheduleRestart();
        super.onTaskRemoved(rootIntent);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ------------------------------------------------------------- lifecycle
    private void startLinksIfConfigured() {
        Config cfg = Config.get(this);
        if (!cfg.hasPassword()) {
            Logx.w("Service", "no password yet; links not started");
            return;
        }
        if (cfg.servers().isEmpty()) {
            Logx.w("Service", "no servers configured");
            return;
        }
        LinkManager lm = LinkManager.get();
        if (lm != null) lm.startAll();
    }

    private void restartLinks() {
        LinkManager lm = LinkManager.get();
        if (lm != null) lm.reload();
        refreshNotification();
    }

    private void startForegroundCompat() {
        try {
            Notification n = Stealth.serviceNotification(this, statusText());
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(Stealth.ID_SERVICE, n, fgsTypes);
            } else {
                startForeground(Stealth.ID_SERVICE, n);
            }
        } catch (Exception e) {
            Logx.e("Service", "startForeground", e);
        }
    }

    /**
     * Add a foreground-service type bit (screen/camera/location) and restart
     * the notification with the union. On Android 14+ each active feature must
     * be covered by a type bit, and removing one must not drop the others.
     * Calls are reference-counted per type bit (a combined camera|mic add is
     * counted for both bits), so overlapping features stay covered.
     */
    public synchronized void addForegroundType(int type) {
        for (int bit = 1; bit <= type; bit <<= 1) {
            if ((type & bit) == 0) continue;
            Integer n = fgsCounts.get(bit);
            fgsCounts.put(bit, n == null ? 1 : n + 1);
        }
        fgsTypes = computeForegroundTypes();
        applyForegroundTypes();
    }

    public synchronized void removeForegroundType(int type) {
        for (int bit = 1; bit <= type; bit <<= 1) {
            if ((type & bit) == 0) continue;
            Integer n = fgsCounts.get(bit);
            if (n == null || n <= 1) fgsCounts.remove(bit);
            else fgsCounts.put(bit, n - 1);
        }
        fgsTypes = computeForegroundTypes();
        applyForegroundTypes();
    }

    private int computeForegroundTypes() {
        int t = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        for (Integer bit : fgsCounts.keySet()) t |= bit;
        return t;
    }

    /**
     * Turn the display on and keep it on briefly. MediaProjection consent
     * sheets and accessibility screenshots cannot be drawn while the display
     * is off (the system service logs "Not drawing due to screen off" and
     * the sheet stays paused), and a secure lock screen at least shows the
     * sheet over the bouncer where the accessibility auto-click can act.
     */
    public synchronized void wakeScreen(long holdMs) {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (brightWake == null) {
                brightWake = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP
                        | PowerManager.ON_AFTER_RELEASE, "vncguard:bright");
                brightWake.setReferenceCounted(false);
            }
            brightWake.acquire(Math.max(1000L, holdMs));
        } catch (Exception e) {
            Logx.w("Service", "wakeScreen: " + e.getMessage());
        }
    }

    /** True when the display is currently interactive (on). */
    public boolean displayAwake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return true;
        }
    }

    private void applyForegroundTypes() {
        try {
            Notification n = Stealth.serviceNotification(this, statusText());
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(Stealth.ID_SERVICE, n, fgsTypes);
            } else {
                startForeground(Stealth.ID_SERVICE, n);
            }
            foregroundType = fgsTypes;
        } catch (Exception e) {
            Logx.w("Service", "foreground types(" + fgsTypes + "): " + e.getMessage());
        }
    }

    public synchronized int foregroundTypes() { return fgsTypes; }

    public void refreshNotification() {
        try {
            Notification n = Stealth.serviceNotification(this, statusText());
            android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(Stealth.ID_SERVICE, n);
        } catch (Exception e) {
            Logx.w("Service", "refreshNotification: " + e.getMessage());
        }
    }

    private String statusText() {
        LinkManager lm = LinkManager.get();
        int ready = lm == null ? 0 : lm.readyCount();
        int total = lm == null ? 0 : lm.snapshot().size();
        if (total == 0) return "Waiting for a controller";
        if (ready == 0) return "Connecting to " + total + " server(s)";
        return "Connected to " + ready + "/" + total + " server(s)";
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vncguard:agent");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Exception e) {
            Logx.w("Service", "wake lock: " + e.getMessage());
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                // LOW_LATENCY (API 29+) is the mode that survives Wi-Fi power
                // save; HIGH_PERF is deprecated but is the only option on 8.x.
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "vncguard:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Logx.w("Service", "wifi lock: " + e.getMessage());
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
    }

    private void scheduleRestart() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(this, BootReceiver.class).setAction(ACTION_RESTART);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(this, 42, i, flags);
            long when = SystemClock.elapsedRealtime() + 15000;
            // Inexact: no SCHEDULE_EXACT_ALARM permission and no Play policy
            // issue. A few seconds of drift on a restart alarm is harmless.
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
            Logx.d("Service", "restart scheduled");
        } catch (Exception e) {
            Logx.w("Service", "scheduleRestart: " + e.getMessage());
        }
    }

    /**
     * Belt-and-braces for OEM task killers: a one-shot 15-minute alarm wakes
     * BootReceiver, which restarts the service only when the process is gone
     * and re-arms the alarm. One-shot (not repeating) because repeating
     * alarms are batched heavily in Doze; setAndAllowWhileIdle still fires
     * roughly every 15 minutes. Inexact avoids SCHEDULE_EXACT_ALARM and its
     * Play declaration. Alarms survive a task swipe but not a force-stop or
     * reboot; every service start re-arms this.
     */
    public static void scheduleWatchdog(Context context) {
        Context c = context.getApplicationContext();
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = watchdogIntent(c);
            am.cancel(pi);
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS, pi);
        } catch (Exception e) {
            Logx.w("Service", "watchdog: " + e.getMessage());
        }
    }

    public static void cancelWatchdog(Context context) {
        Context c = context.getApplicationContext();
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(watchdogIntent(c));
        } catch (Exception ignored) {}
    }

    private static PendingIntent watchdogIntent(Context c) {
        Intent i = new Intent(c, BootReceiver.class).setAction(ACTION_WATCHDOG);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, 43, i, flags);
    }

    /** Reconnect immediately when a network appears, instead of waiting for backoff. */
    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    handler.removeCallbacks(networkReload);
                    handler.postDelayed(networkReload, 2000);
                }
                @Override public void onLost(Network network) {
                    // Give the replacement network (Wi-Fi -> cell) a moment;
                    // a link that is still READY keeps running untouched.
                    handler.removeCallbacks(networkReload);
                    handler.postDelayed(networkReload, 4000);
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            Logx.w("Service", "network callback: " + e.getMessage());
        }
    }

    private void startSmsObserver() {
        try {
            if (!Perms.granted(this, android.Manifest.permission.READ_SMS)) return;
            smsObserver = new SmsStore.Observer(this, messages -> {
                try {
                    JSONObject o = new JSONObject();
                    o.put("messages", messages);
                    broadcastEvent("sms", o);
                } catch (Exception ignored) {}
            });
            smsObserver.start();
        } catch (Exception e) {
            Logx.w("Service", "sms observer: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- public
    public ScreenStreamer screen() {
        if (screen == null) screen = new ScreenStreamer(this);
        return screen;
    }

    public CameraRender camera() {
        if (camera == null) camera = new CameraRender(this);
        return camera;
    }

    public MicCapture mic() {
        if (mic == null) mic = new MicCapture(this);
        return mic;
    }

    public AvRecorder av() {
        if (av == null) av = new AvRecorder(this);
        return av;
    }

    public void askForScreenConsent() {
        // The consent sheet cannot draw (or be auto-clicked) with the
        // display off, so wake it first; the lock holds for the whole flow.
        wakeScreen(30000);
        try {
            Intent i = new Intent(this, ConsentActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
        } catch (Exception e) {
            Logx.w("Service", "askForScreenConsent: " + e.getMessage());
        }
        // Fallback only: if the background start was blocked or the
        // accessibility service could not click the dialog, the notification
        // is the way in. With the guard running the dialog is accepted in
        // about a second and this never appears.
        handler.postDelayed(() -> {
            try {
                // consentDone() is called as soon as the sheet returns, and
                // take() consumes the token when the stream starts. Either
                // way the fallback is stale: never post a "tap to allow"
                // alert after the permission is already in hand.
                if (!ScreenPermission.consentPending()) return;
                if (ScreenPermission.available()) return;
                if (screen != null && screen.isStreaming()) return;
                Intent i = new Intent(this, ConsentActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(this, 31, i, flags);
                Stealth.alert(this, "Screen sharing requested",
                        "Tap to let the parent view this screen.", pi);
                broadcastEvent("needs_consent", new JSONObject().put("kind", "screen"));
            } catch (Exception e) {
                Logx.w("Service", "consent fallback: " + e.getMessage());
            }
        }, 4000);
    }

    public void restartAgent() {
        Logx.d("Service", "restart requested");
        restartLinks();
        if (smsObserver != null) {
            try { smsObserver.stop(); } catch (Exception ignored) {}
            smsObserver = null;
        }
        startSmsObserver();
    }

    public void stopAgent() {
        Logx.d("Service", "stop requested");
        cancelWatchdog(this);
        try { stopForeground(true); } catch (Exception ignored) {}
        stopSelf();
    }

    public static void broadcastEvent(String event, JSONObject data) {
        AgentService svc = INSTANCE;
        if (svc == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("event", event);
            if (data != null) o.put("data", data);
            for (CommandDispatcher d : svc.dispatchers.values()) {
                Link l = d.link();
                if (l != null && l.isReady()) l.sendJson(o);
            }
        } catch (Exception ignored) {}
    }

    public static void broadcastJson(JSONObject o) {
        AgentService svc = INSTANCE;
        if (svc == null || o == null) return;
        for (CommandDispatcher d : svc.dispatchers.values()) {
            Link l = d.link();
            if (l != null && l.isReady()) l.sendJson(o);
        }
    }

    // ------------------------------------------------------------ Link.Listener
    @Override public void onLinkState(Link link) {
        handler.post(this::refreshNotification);
    }

    @Override public void onLinkReady(Link link, JSONObject ack) {
        CommandDispatcher d = new CommandDispatcher(this, link);
        CommandDispatcher old = dispatchers.put(link.id(), d);
        if (old != null) old.shutdown();
        try { if (screen != null) screen.resumeFor(link); } catch (Exception ignored) {}
        refreshNotification();
        try {
            JSONObject o = new JSONObject();
            o.put("event", "link_ready");
            o.put("data", new JSONObject()
                    .put("id", link.id())
                    .put("host", link.server().host)
                    .put("type", link.server().type)
                    .put("session", link.session())
                    .put("server", ack.optString("server", "")));
            link.sendJson(o);
        } catch (Exception ignored) {}
        Logx.d("Service", "link ready " + link.server().display());
    }

    @Override public void onLinkJson(Link link, JSONObject obj) {
        CommandDispatcher d = dispatchers.get(link.id());
        if (d == null) {
            d = new CommandDispatcher(this, link);
            dispatchers.put(link.id(), d);
        }
        d.onJson(obj);
    }

    @Override public void onLinkBinary(Link link, int type, byte[] data) {
        CommandDispatcher d = dispatchers.get(link.id());
        if (d != null) d.onBinary(type, data);
    }

    @Override public void onLinkClosed(Link link, String reason) {
        CommandDispatcher d = dispatchers.remove(link.id());
        if (d != null) d.shutdown();
        try { if (screen != null) screen.linkLost(link); } catch (Exception ignored) {}
        try { if (camera != null) camera.linkLost(link); } catch (Exception ignored) {}
        try { if (mic != null) mic.linkLost(link); } catch (Exception ignored) {}
        handler.post(this::refreshNotification);
    }
}
