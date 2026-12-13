package com.vncguard.agent;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Parent-facing setup and control panel.  Password gated after first run. */
public final class SetupActivity extends Activity {
    private static final int REQ_PERMS = 100;
    private static final int REQ_SCREEN = 101;
    private static final long UNLOCK_MS = 5 * 60 * 1000L;
    private static long unlockedUntil = 0;

    private Config cfg;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService cryptoPool;
    private boolean busy = false;
    private final List<View> busyDisabled = new ArrayList<>();
    private TextView statusView;
    private boolean mainShown = false;
    private long lastMainAt = 0;
    private int wrong = 0;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cryptoPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vnc-crypto");
            t.setDaemon(true);
            return t;
        });
        cfg = Config.get(this);
        Stealth.ensureChannels(this);
        if (!cfg.hasPassword()) {
            showFirstRun();
        } else if (System.currentTimeMillis() > unlockedUntil) {
            showUnlock();
        } else {
            showMain();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // Returning to an unlocked main screen after the unlock window expired
        // must ask for the password again; otherwise a parent who unlocked once
        // and put the phone down leaves the settings open indefinitely.
        if (cfg.hasPassword() && mainShown && System.currentTimeMillis() > unlockedUntil) {
            showUnlock();
            return;
        }
        if (mainShown && System.currentTimeMillis() - lastMainAt > 600) {
            // Returning from a system settings screen: rebuild status rows.
            showMain();
        }
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (cryptoPool != null) cryptoPool.shutdownNow();
        super.onDestroy();
    }

    /**
     * Run a PBKDF2-heavy action on a worker thread, then the UI follow-up on
     * the main thread. 120,000 iterations can take seconds on old devices, so
     * nothing that derives a key may run in a click handler.
     */
    private void derive(final Runnable work, final Runnable done) {
        if (busy) return;
        setBusy(true);
        try {
            cryptoPool.execute(() -> {
                try {
                    work.run();
                } finally {
                    handler.post(() -> {
                        setBusy(false);
                        if (!isFinishing() && !isDestroyed()) done.run();
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            setBusy(false);
        }
    }

    private void setBusy(boolean value) {
        if (busy == value) return;
        busy = value;
        View root = findViewById(android.R.id.content);
        if (value) {
            busyDisabled.clear();
            disableButtons(root);
        } else {
            for (View v : busyDisabled) v.setEnabled(true);
            busyDisabled.clear();
        }
    }

    private void disableButtons(View v) {
        if (v == null) return;
        if (v instanceof Button && v.isEnabled()) {
            v.setEnabled(false);
            busyDisabled.add(v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) disableButtons(g.getChildAt(i));
        }
    }

    // ------------------------------------------------------------- first run
    private void showFirstRun() {
        mainShown = false;
        LinearLayout root = page();
        root.addView(title("VNC Guard"));
        root.addView(body("A lightweight parental-control and remote-support agent. "
                + "Set the parent password first. You will need it to change permissions, "
                + "disable protection, or uninstall the app."));
        root.addView(space(10));

        EditText name = field("Device name (optional)", cfg.deviceName(), false);
        EditText pw = field("Parent password (at least 4 characters)", "", true);
        EditText pw2 = field("Repeat password", "", true);
        root.addView(name);
        root.addView(pw);
        root.addView(pw2);

        final Button[] setRef = new Button[1];
        setRef[0] = button("Set password and continue", () -> {
            final String a = pw.getText().toString();
            final String b = pw2.getText().toString();
            if (a.length() < 4) { toast("Password must be at least 4 characters"); return; }
            if (!a.equals(b)) { toast("Passwords do not match"); return; }
            final String n = name.getText().toString().trim();
            setRef[0].setText("Deriving key…");
            derive(() -> cfg.setPassword(a), () -> {
                setRef[0].setText("Set password and continue");
                if (!n.isEmpty()) cfg.setDeviceName(n);
                unlockedUntil = System.currentTimeMillis() + UNLOCK_MS;
                toast("Password set. Now add a controller server.");
                showMain();
            });
        });
        Button set = setRef[0];
        root.addView(set);
        root.addView(space(12));
        root.addView(note("There is no password recovery. Write it down. "
                + "The controller must use the same password."));
        setContentView(scroll(root));
    }

    // ---------------------------------------------------------------- unlock
    private void showUnlock() {
        mainShown = false;
        LinearLayout root = page();
        root.addView(title("VNC Guard is locked"));
        root.addView(body("Enter the parent password to open settings."));
        EditText pw = field("Parent password", "", true);
        root.addView(pw);
        final Button[] unlockRef = new Button[1];
        unlockRef[0] = button("Unlock", () -> {
            final String entered = pw.getText().toString();
            final boolean[] ok = {false};
            unlockRef[0].setText("Checking…");
            derive(() -> ok[0] = cfg.checkPassword(entered), () -> {
                unlockRef[0].setText("Unlock");
                if (ok[0]) {
                    unlockedUntil = System.currentTimeMillis() + UNLOCK_MS;
                    wrong = 0;
                    showMain();
                } else {
                    wrong++;
                    pw.setText("");
                    toast("Wrong password (" + wrong + ")");
                    if (wrong >= 5) finish();
                }
            });
        });
        Button unlock = unlockRef[0];
        root.addView(unlock);
        root.addView(space(10));
        root.addView(note("Forgot the password? The protection cannot be bypassed without it. "
                + "A device-owner install can be reset only by factory reset."));
        setContentView(scroll(root));
    }

    // ------------------------------------------------------------------ main
    private void showMain() {
        mainShown = true;
        lastMainAt = System.currentTimeMillis();
        LinearLayout root = page();
        root.addView(title("VNC Guard"));
        root.addView(note("Parent settings — " + DeviceInfo.appVersion(this) + " — Android " + Build.VERSION.RELEASE));

        // Status
        LinearLayout statusCard = card();
        statusCard.addView(section("Status"));
        statusView = body("");
        statusView.setTextIsSelectable(true);
        statusCard.addView(statusView);
        LinearLayout statusButtons = row();
        statusButtons.addView(smallButton("Start", () -> {
            if (!cfg.hasPassword()) { toast("Set a password first"); return; }
            if (cfg.servers().isEmpty()) { toast("Add a controller server first"); return; }
            BootReceiver.startAgent(this);
            handler.postDelayed(this::refreshStatus, 1200);
        }));
        statusButtons.addView(smallButton("Restart", () -> {
            AgentService svc = AgentService.get();
            if (svc != null) svc.restartAgent(); else BootReceiver.startAgent(this);
            handler.postDelayed(this::refreshStatus, 1200);
        }));
        statusButtons.addView(smallButton("Stop", () -> {
            AgentService svc = AgentService.get();
            if (svc != null) svc.stopAgent();
            handler.postDelayed(this::refreshStatus, 600);
        }));
        statusButtons.addView(smallButton("Refresh", this::refreshStatus));
        statusCard.addView(statusButtons);
        root.addView(statusCard);

        // A disabled accessibility service makes the uninstall guard a no-op.
        // Check the live instance too: MIUI/HyperOS sometimes keep the setting
        // "enabled" while the service process is not connected.
        boolean accOn = DeviceInfo.accessibilityEnabled(this);
        boolean guardLive = GuardAccessibilityService.isRunning();
        if (cfg.guardEnabled() && (!accOn || !guardLive)) {
            LinearLayout warn = card();
            warn.addView(section("Uninstall protection is OFF"));
            warn.addView(note(!accOn
                    ? "The accessibility service is not enabled, so the password guard "
                      + "cannot see the uninstall or force-stop screen. Enable it now and turn on "
                      + "VNC Guard in the accessibility list."
                    : "Accessibility is enabled in settings, but the VNC Guard service is not "
                      + "connected (the system may have stopped it). Turn it off and on again "
                      + "in the accessibility list, then reopen this app."));
            warn.addView(button("Enable uninstall guard", () ->
                    openSettingsSafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
            warn.addView(note("Still not connecting after toggling it off and on? "
                    + "On Android 13+ a sideloaded app must also be allowed in "
                    + "App info → ⋮ → “Allow restricted settings” before its "
                    + "accessibility service may bind. Then toggle it again."));
            warn.addView(button("Open app info (restricted settings)", () ->
                    openSettingsSafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())))));
            root.addView(warn);
        }
        if (!isIgnoringBattery()) {
            LinearLayout power = card();
            power.addView(section("Connection during sleep"));
            power.addView(note("Android restricts network access in Doze for apps that are not "
                    + "battery-exempt, so the controller can lose the phone when the screen is "
                    + "off. Allow background activity for VNC Guard (and, on Xiaomi/HyperOS, set "
                    + "Battery saver to “No restrictions” and allow autostart)."));
            power.addView(button("Allow background activity", () -> {
                try {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    openSettingsSafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            }));
            root.addView(power);
        }

        // Xiaomi/MIUI/HyperOS phones apply their own background rules on
        // top of Android's; without these the agent is killed and camera,
        // screen capture and boot start silently stop working even with
        // every Android permission granted.
        if (DeviceInfo.isXiaomi(this)) {
            LinearLayout miui = card();
            miui.addView(section("Xiaomi / HyperOS background survival"));
            Boolean autostart = DeviceInfo.miuiAutostartAllowed(this);
            miui.addView(note("Autostart currently: "
                    + (autostart == null ? "unknown" : autostart ? "allowed" : "NOT allowed")
                    + ". Allow autostart, set Battery saver to “No restrictions”, "
                    + "and lock VNC Guard in Recents. Without this, HyperOS "
                    + "kills the agent and blocks boot start/camera/screen."));
            miui.addView(button("Autostart settings", () -> openXiaomiSetting("autostart")));
            miui.addView(button("Battery saver settings", () -> openXiaomiSetting("battery")));
            miui.addView(button("Xiaomi app permissions", () -> openXiaomiSetting("permissions")));
            root.addView(miui);
        }

        // Servers
        LinearLayout serverCard = card();
        List<Config.Server> servers = cfg.servers();
        serverCard.addView(section("Controller servers (" + servers.size() + "/5)"));
        serverCard.addView(note("The app connects out to every enabled server. HTTPS is the "
                + "recommended transport; HTTP and raw TCP also work. Ports are optional: "
                + "defaults are HTTPS 8443, HTTP 8080, TCP 9443. You can also paste a full "
                + "URL such as https://host:8443 or a tunnel name."));
        if (!DefaultServer.URL.isEmpty()) {
            serverCard.addView(note("Test build: " + DefaultServer.URL
                    + " is pre-added with 'allow self-signed'. Remove it with the button on "
                    + "its row, or add your own servers below."));
        }
        if (servers.isEmpty()) {
            serverCard.addView(body("No servers yet."));
        } else {
            for (Config.Server s : servers) serverCard.addView(serverRow(s));
        }
        Button add = button("+ Add server", () -> serverDialog(null));
        add.setEnabled(servers.size() < 5);
        serverCard.addView(add);
        root.addView(serverCard);

        // Password
        LinearLayout pwCard = card();
        pwCard.addView(section("Password"));
        pwCard.addView(note("Changing the password reconnects all servers. Update the controller too."));
        pwCard.addView(button("Change password", this::changePasswordDialog));
        pwCard.addView(button("Lock settings now", () -> {
            unlockedUntil = 0;
            showUnlock();
        }));
        root.addView(pwCard);

        // Permissions
        LinearLayout permCard = card();
        permCard.addView(section("Permissions"));
        permCard.addView(note("Grant what you need. Every permission can be revoked from Android "
                + "settings; the uninstall guard asks for the parent password when it detects "
                + "an attempt to remove or disable the app."));
        addPermissionRows(permCard);
        root.addView(permCard);

        // Protection
        LinearLayout protCard = card();
        protCard.addView(section("Protection & stealth"));
        CheckBox guard = check("Uninstall / permission guard (accessibility)", cfg.guardEnabled(), v -> {
            cfg.setGuardEnabled(v);
            if (v && !DeviceInfo.accessibilityEnabled(this)) {
                toast("Now enable the VNC Guard accessibility service below");
            }
        });
        protCard.addView(guard);
        final CheckBox[] hideRef = new CheckBox[1];
        final boolean[] revertingHide = {false};
        hideRef[0] = check("Hide launcher icon", cfg.hideIcon(), v -> {
            if (revertingHide[0]) return;
            if (!v) {
                Stealth.setIconHidden(this, false);
                toast("Icon restored");
                return;
            }
            confirm("Hide the launcher icon?",
                    "Open the app later by dialing *#*#8422#*#*. The service keeps running. "
                            + "A home-screen shortcut may stay until the launcher refreshes or the phone reboots.",
                    () -> {
                        Stealth.setIconHidden(this, true);
                        toast("Icon hidden. Dial *#*#8422#*#* to open.");
                    },
                    () -> {
                        // Cancelled: put the checkbox back without re-running
                        // the "icon restored" branch.
                        revertingHide[0] = true;
                        hideRef[0].setChecked(false);
                        revertingHide[0] = false;
                    });
        });
        protCard.addView(hideRef[0]);
        protCard.addView(note(Stealth.isIconHidden(this)
                ? "Launcher icon: hidden (launcher component disabled). Some launchers keep a "
                        + "cached icon until they restart; tap Refresh launcher now, or reboot "
                        + "once. Dial *#*#8422#*#* to open the app."
                : "Launcher icon: visible."));
        protCard.addView(button("Refresh launcher now", () -> {
            Stealth.refreshLauncher(this);
            toast("Launcher refresh requested. If the icon remains, reboot once.");
        }));
        CheckBox stealth = check("Disguise service notification (Android still requires one)", cfg.stealth(), v -> {
            cfg.setStealth(v);
            AgentService svc = AgentService.get();
            if (svc != null) svc.refreshNotification();
            toast(v ? "Notification disguised" : "Notification normal");
        });
        protCard.addView(stealth);
        boolean noticeHidden = Stealth.serviceNotificationHidden(this);
        protCard.addView(note(noticeHidden
                ? "Service notice: hidden by Android settings. The foreground service keeps running."
                : "Service notice: visible. Android requires one for a background service. "
                        + "Tap below and turn off “System service” to hide it; the service keeps running."));
        protCard.addView(button("Hide service notification", this::hideNotificationDialog));
        protCard.addView(note(DeviceInfo.deviceOwner(this)
                ? "Uninstall protection: device owner — a hard block is available below."
                : "Uninstall protection: accessibility guard only. Set device owner for a hard block; "
                        + "without it the guard asks for the password but cannot stop a determined user."));
        protCard.addView(button("Uninstall block (device owner)", this::uninstallBlockDialog));
        CheckBox auto = check("Start automatically after reboot", cfg.autoStart(), v -> cfg.setAutoStart(v));
        protCard.addView(auto);
        protCard.addView(note("Persistence: boot receiver + a 15-minute watchdog alarm revive the agent "
                + "after a reboot or a task-killer swipe. Xiaomi/Huawei/Samsung also have their own "
                + "autostart list — allow the app there. Force-stop disables restarts until the app "
                + "is opened again (Android platform limit; only device owner/root can override it)."));
        protCard.addView(button("Device owner instructions", () ->
                textDialog("Device owner mode", DeviceAdminController.deviceOwnerInstructions())));
        protCard.addView(button("Lock device now", () -> {
            JSONObject r = DeviceAdminController.lock(this);
            toast(r.optBoolean("ok") ? "Locked" : r.optString("error", "Cannot lock"));
        }));
        protCard.addView(button("Wipe device (danger)", this::wipeDialog));
        root.addView(protCard);

        // Logs
        LinearLayout logCard = card();
        logCard.addView(section("Recent log"));
        TextView log = body("");
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        String dump = Logx.dump();
        String[] lines = dump.split("\n");
        StringBuilder tail = new StringBuilder();
        int start = Math.max(0, lines.length - 18);
        for (int i = start; i < lines.length; i++) tail.append(lines[i]).append('\n');
        log.setText(tail.length() == 0 ? "(empty)" : tail.toString());
        log.setTextIsSelectable(true);
        logCard.addView(log);
        LinearLayout logButtons = row();
        logButtons.addView(smallButton("Refresh", this::showMain));
        logButtons.addView(smallButton("Clear", () -> { Logx.clear(); showMain(); }));
        logCard.addView(logButtons);
        root.addView(logCard);

        // About
        LinearLayout about = card();
        about.addView(section("About"));
        about.addView(note("Security: PBKDF2-HMAC-SHA256 (120k) password, HMAC-SHA256 challenge, "
                + "TLS for HTTPS, AES-256-GCM for HTTP/TCP, optional certificate pinning. "
                + "The controller is a single Python file and runs on any OS with Python 3.8+."));
        about.addView(note("Controller examples:\n"
                + "  python3 vnc_controll.py --https --port 8443\n"
                + "  python3 vnc_controll.py --http --port 8080\n"
                + "  python3 vnc_controll.py --tcp --port 9443"));
        about.addView(note("Android 14+ asks for screen-capture confirmation for each new capture session. "
                + "Android does not allow a normal app to hide its foreground-service notification "
                + "completely; stealth mode makes it minimal and silent."));
        root.addView(about);

        ScrollView sv = scroll(root);
        setContentView(sv);
        refreshStatus();
    }

    private View serverRow(Config.Server s) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), 0xFFE0E6EA);
        box.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        box.setLayoutParams(lp);

        TextView t = new TextView(this);
        t.setText(s.type.toUpperCase(Locale.US) + "  " + s.host + ":" + s.port
                + (s.name == null || s.name.equals(s.host) ? "" : "  (" + s.name + ")"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTextColor(0xFF102A43);
        box.addView(t);

        String state = s.enabled ? "enabled" : "disabled";
        Link l = LinkManager.get() == null ? null : LinkManager.get().link(s.id);
        if (l != null) {
            state = l.state().name().toLowerCase(Locale.US);
            if (l.isReady()) state = "connected" + (l.rtt() >= 0 ? " (" + l.rtt() + " ms)" : "");
            String ep = l.endpoint();
            if (!ep.isEmpty()) state += "  [" + ep + "]";
            if (!l.lastError().isEmpty() && !l.isReady()) state += " — " + l.lastError();
        }
        TextView st = new TextView(this);
        st.setText(state);
        st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        st.setTextColor(l != null && l.isReady() ? 0xFF137A4B : 0xFF6B7785);
        box.addView(st);

        LinearLayout buttons = row();
        buttons.addView(smallButton("Test", () -> testServer(s)));
        buttons.addView(smallButton("Edit", () -> serverDialog(s)));
        buttons.addView(smallButton(s.enabled ? "Disable" : "Enable", () -> {
            s.enabled = !s.enabled;
            cfg.updateServer(s);
            LinkManager lm = LinkManager.get();
            if (lm != null) {
                lm.remove(s.id);
                if (s.enabled) lm.addAndStart(s);
            }
            showMain();
        }));
        buttons.addView(smallButton("Delete", () -> confirm("Delete this server?",
                s.display(), () -> {
                    cfg.removeServer(s.id);
                    LinkManager lm = LinkManager.get();
                    if (lm != null) lm.remove(s.id);
                    showMain();
                })));
        box.addView(buttons);
        return box;
    }

    /** Run the same connect path as Link and report the exact failing stage. */
    private void testServer(Config.Server s) {
        toast("Testing " + s.host + ":" + s.port + "…");
        new Thread(() -> {
            String report = ConnectionTest.run(s);
            runOnUiThread(() -> textDialog("Connection test", report));
        }, "conn-test").start();
    }

    private void hideNotificationDialog() {
        if (Stealth.serviceNotificationHidden(this)) {
            toast("The service notice is already hidden");
            return;
        }
        confirm("Hide the service notification?",
                "Android requires a notification for a background service. On the next screen "
                        + "turn off “System service” (scroll to Category if you land on the app "
                        + "page). The service keeps running; Android may still list it under "
                        + "Settings > Active apps.",
                () -> {
                    Intent i;
                    if (Build.VERSION.SDK_INT >= 26) {
                        i = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                                .putExtra(Settings.EXTRA_CHANNEL_ID, Stealth.CH_SERVICE);
                    } else {
                        i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                    }
                    openSettingsSafe(i);
                });
    }

    // --------------------------------------------------------------- dialogs
    private void serverDialog(Config.Server existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        Spinner type = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"HTTPS (WebSocket over TLS)", "HTTP (WebSocket)", "TCP (raw)"});
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        type.setAdapter(adapter);
        if (existing != null) {
            if ("http".equals(existing.type)) type.setSelection(1);
            else if ("tcp".equals(existing.type)) type.setSelection(2);
        }
        box.addView(label("Transport"));
        box.addView(type);

        EditText host = field("Host or URL (e.g. 192.168.1.10, xxxx.ngrok-free.app, tailnet name)", existing == null ? "" : existing.host, false);
        EditText port = field("Port (optional: HTTPS 8443, HTTP 8080, TCP 9443)",
                existing == null ? "" : String.valueOf(existing.port), false);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText name = field("Name (optional)", existing == null ? "" : existing.name, false);
        EditText pin = field("TLS certificate SHA-256 pin (optional)", existing == null ? "" : existing.pin, false);
        CheckBox insecure = new CheckBox(this);
        insecure.setText("Allow self-signed certificate (HTTPS)");
        insecure.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        insecure.setChecked(existing != null && existing.insecure);
        box.addView(host);
        box.addView(port);
        box.addView(name);
        box.addView(label("HTTPS pinning"));
        box.addView(pin);
        box.addView(insecure);
        box.addView(note("HTTPS uses the system trust store by default. For a self-signed controller, "
                + "paste the SHA-256 fingerprint printed by vnc_controll.py, or tick the self-signed box. "
                + "HTTP/TCP are protected with AES-256-GCM using the parent password."));

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add controller server" : "Edit controller server")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null);
        AlertDialog d = b.create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int idx = type.getSelectedItemPosition();
            String ty = idx == 1 ? "http" : (idx == 2 ? "tcp" : "https");
            Config.Server parsed = Config.parseServer(ty, host.getText().toString(), port.getText().toString(),
                    pin.getText().toString(), insecure.isChecked());
            if (parsed == null) {
                toast("Invalid host or port");
                return;
            }
            String nm = name.getText().toString().trim();
            if (!nm.isEmpty()) parsed.name = nm;
            if (existing == null) {
                String err = cfg.addServer(parsed);
                if (err != null) { toast(err); return; }
                LinkManager lm = LinkManager.get();
                if (lm != null) lm.addAndStart(parsed);
                else BootReceiver.startAgent(this);
            } else {
                parsed.id = existing.id;
                parsed.enabled = existing.enabled;
                cfg.updateServer(parsed);
                LinkManager lm = LinkManager.get();
                if (lm != null) {
                    lm.remove(parsed.id);
                    if (parsed.enabled) lm.addAndStart(parsed);
                } else {
                    BootReceiver.startAgent(this);
                }
            }
            d.dismiss();
            showMain();
        }));
        d.show();
    }

    private void changePasswordDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));
        EditText oldPw = field("Current password", "", true);
        EditText newPw = field("New password", "", true);
        EditText again = field("Repeat new password", "", true);
        box.addView(oldPw);
        box.addView(newPw);
        box.addView(again);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Change parent password")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Change", null);
        AlertDialog d = b.create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            final String a = newPw.getText().toString();
            if (a.length() < 4) { toast("New password is too short"); return; }
            if (!a.equals(again.getText().toString())) { toast("New passwords do not match"); return; }
            final String old = oldPw.getText().toString();
            final boolean[] ok = {false};
            d.getButton(AlertDialog.BUTTON_POSITIVE).setText("Changing…");
            d.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            derive(() -> ok[0] = cfg.changePassword(old, a), () -> {
                if (!d.isShowing()) return;
                d.getButton(AlertDialog.BUTTON_POSITIVE).setText("Change");
                d.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                if (!ok[0]) { toast("Current password is wrong"); return; }
                LinkManager lm = LinkManager.get();
                if (lm != null) lm.reload();
                d.dismiss();
                toast("Password changed. Update the controller password too.");
                showMain();
            });
        }));
        d.show();
    }

    private void wipeDialog() {
        showPasswordDialog("Confirm device wipe", () -> {
            EditText input = field("Type WIPE to erase all data", "", false);
            new AlertDialog.Builder(this)
                    .setTitle("Wipe this device?")
                    .setMessage("This performs a factory reset through device admin. It cannot be undone.")
                    .setView(input)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Wipe", (d, w) -> {
                        JSONObject r = DeviceAdminController.wipe(this, input.getText().toString().trim());
                        toast(r.optBoolean("ok") ? "Wipe requested" : r.optString("error", "Wipe failed"));
                    })
                    .show();
        });
    }

    private void uninstallBlockDialog() {
        showPasswordDialog("Uninstall protection", () -> {
            new AlertDialog.Builder(this)
                    .setTitle("Uninstall block")
                    .setMessage(DeviceInfo.deviceOwner(this)
                            ? "Device owner mode can prevent uninstall entirely. Choose Allow to lift the block."
                            : "Device owner mode is required for a hard block. This install is not device owner, "
                                    + "so the command will fail; the accessibility guard remains the only protection.")
                    .setNeutralButton("Cancel", null)
                    .setNegativeButton("Allow uninstall", (d, w) -> {
                        JSONObject r = DeviceAdminController.setUninstallBlocked(this, false);
                        toast(r.optBoolean("ok") ? "Uninstall allowed" : r.optString("error", "Failed"));
                    })
                    .setPositiveButton("Block uninstall", (d, w) -> {
                        JSONObject r = DeviceAdminController.setUninstallBlocked(this, true);
                        toast(r.optBoolean("ok") ? "Uninstall blocked" : r.optString("error", "Failed"));
                    })
                    .show();
        });
    }

    private void showPasswordDialog(String title, Runnable onOk) {
        EditText pw = field("Parent password", "", true);
        final AlertDialog[] holder = new AlertDialog[1];
        holder[0] = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(pw)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", null)
                .create();
        holder[0].setOnShowListener(x -> holder[0].getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    final String entered = pw.getText().toString();
                    final boolean[] ok = {false};
                    holder[0].getButton(AlertDialog.BUTTON_POSITIVE).setText("Checking…");
                    holder[0].getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                    derive(() -> ok[0] = cfg.checkPassword(entered), () -> {
                        if (!holder[0].isShowing()) return;
                        holder[0].getButton(AlertDialog.BUTTON_POSITIVE).setText("Continue");
                        holder[0].getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        if (ok[0]) {
                            holder[0].dismiss();
                            onOk.run();
                        } else {
                            toast("Wrong password");
                        }
                    });
                }));
        holder[0].show();
    }

    private void textDialog(String title, String text) {
        TextView t = body(text);
        t.setTextIsSelectable(true);
        t.setPadding(dp(18), dp(8), dp(18), dp(8));
        new AlertDialog.Builder(this).setTitle(title).setView(t).setPositiveButton("Close", null).show();
    }

    private void confirm(String title, String message, Runnable yes) {
        confirm(title, message, yes, null);
    }

    private void confirm(String title, String message, Runnable yes, Runnable no) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("Cancel", (d, w) -> { if (no != null) no.run(); })
                .setPositiveButton("Continue", (d, w) -> yes.run())
                .show();
    }

    // ------------------------------------------------------------- permissions
    private void addPermissionRows(LinearLayout card) {
        boolean notif = Build.VERSION.SDK_INT < 33 || Perms.granted(this, Manifest.permission.POST_NOTIFICATIONS);
        card.addView(permRow("Notifications (optional)", notif, "Grant", () -> {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
            else openSettingsSafe(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        }));

        boolean camera = Perms.granted(this, Manifest.permission.CAMERA);
        card.addView(permRow("Camera", camera, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMS)));

        boolean mic = Perms.granted(this, Manifest.permission.RECORD_AUDIO);
        card.addView(permRow("Microphone", mic, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMS)));

        boolean sms = Perms.granted(this, Manifest.permission.READ_SMS)
                && Perms.granted(this, Manifest.permission.SEND_SMS);
        card.addView(permRow("SMS (read/send)", sms, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.READ_SMS,
                        Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS}, REQ_PERMS)));

        boolean contacts = Perms.granted(this, Manifest.permission.READ_CONTACTS);
        card.addView(permRow("Contacts", contacts, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.READ_CONTACTS,
                        Manifest.permission.WRITE_CONTACTS}, REQ_PERMS)));

        boolean calls = Perms.granted(this, Manifest.permission.READ_CALL_LOG);
        card.addView(permRow("Call log", calls, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.READ_CALL_LOG,
                        Manifest.permission.READ_PHONE_STATE}, REQ_PERMS)));

        boolean loc = DeviceInfo.hasLocation(this);
        card.addView(permRow("Location", loc, "Grant", () ->
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMS)));

        boolean bgLoc = Build.VERSION.SDK_INT < 29 || Perms.granted(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION);
        card.addView(permRow("Background location", bgLoc, "Settings", () -> {
            if (Build.VERSION.SDK_INT >= 29) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_PERMS);
            }
            openSettingsSafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        }));

        boolean files = DeviceInfo.allFiles(this);
        card.addView(permRow("Files (all files access)", files, "Grant", () -> {
            if (Build.VERSION.SDK_INT >= 30) {
                openSettingsSafe(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERMS);
            }
        }));

        boolean acc = DeviceInfo.accessibilityEnabled(this);
        card.addView(permRow("Accessibility (remote input + guard)", acc, "Open", () ->
                openSettingsSafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));

        boolean nls = DeviceInfo.notificationAccess(this);
        card.addView(permRow("Notification access", nls, "Open", () ->
                openSettingsSafe(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))));

        boolean admin = DeviceInfo.adminActive(this);
        card.addView(permRow("Device admin", admin, "Enable", () -> {
            try { startActivity(DeviceAdminController.addAdminIntent(this)); }
            catch (Exception e) { toast("No device-admin screen: " + e.getMessage()); }
        }));

        boolean batt = isIgnoringBattery();
        card.addView(permRow("Battery optimization exemption", batt, "Grant", () -> {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                openSettingsSafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        }));

        boolean overlay = Perms.canOverlay(this);
        card.addView(permRow("Display over other apps", overlay, "Grant", () ->
                openSettingsSafe(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())))));

        boolean writeSettings = Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(this);
        card.addView(permRow("Modify system settings (brightness)", writeSettings, "Grant", () ->
                openSettingsSafe(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())))));

        boolean install = DeviceInfo.canInstall(this);
        card.addView(permRow("Install unknown apps", install, "Grant", () ->
                openSettingsSafe(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())))));

        boolean usage = DeviceInfo.usageAccess(this);
        card.addView(permRow("Usage access", usage, "Grant", () ->
                openSettingsSafe(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))));

        boolean screen = ScreenPermission.available()
                || (AgentService.get() != null && AgentService.get().screen().isStreaming());
        card.addView(permRow("Screen capture consent", screen, "Grant", this::requestScreen));

        boolean ime = imeEnabled();
        card.addView(permRow("Remote keyboard (IME)", ime, "Enable", () -> {
            openSettingsSafe(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            handler.postDelayed(() -> {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showInputMethodPicker();
            }, 800);
        }));
    }

    private View permRow(String name, boolean granted, String action, Runnable run) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(0, dp(5), 0, dp(5));
        TextView t = new TextView(this);
        t.setText(name + "\n" + (granted ? "Granted" : "Needed"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTextColor(0xFF102A43);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(t);
        Button b = smallButton(granted ? "Settings" : action, run);
        box.addView(b);
        return box;
    }

    private boolean isIgnoringBattery() {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean imeEnabled() {
        try {
            String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_INPUT_METHODS);
            return s != null && s.contains(getPackageName() + "/" + RemoteImeService.class.getName());
        } catch (Exception e) {
            return false;
        }
    }

    private void requestScreen() {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm == null) { toast("MediaProjection unavailable"); return; }
            // Ask the accessibility service to confirm the system sheet
            // (same auto-accept as the remote screen_start flow).
            ScreenPermission.expectConsent(60000);
            GuardAccessibilityService.scanForConsent();
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN);
        } catch (Exception e) {
            toast("Screen capture: " + e.getMessage());
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            boolean any = false;
            for (int r : grantResults) if (r == PackageManager.PERMISSION_GRANTED) any = true;
            toast(any ? "Permissions updated" : "Permission not granted");
            showMain();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCREEN) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenPermission.set(resultCode, data);
                BootReceiver.startAgent(this);
                try {
                    startService(new Intent(this, AgentService.class).setAction(AgentService.ACTION_SCREEN_READY));
                } catch (Exception ignored) {}
                toast("Screen capture ready. Ask the controller to start screen sharing.");
            } else {
                toast("Screen capture was not granted");
            }
            showMain();
        }
    }

    /** MIUI/HyperOS security-center screens (verified component names;
     *  older/newer builds rename them, hence the app-settings fallback). */
    private void openXiaomiSetting(String which) {
        Intent i;
        if ("battery".equals(which)) {
            i = new Intent().setComponent(new ComponentName(
                    "com.miui.securitycenter", "com.miui.powercenter.PowerSettings"));
        } else if ("permissions".equals(which)) {
            i = new Intent().setComponent(new ComponentName(
                    "com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity"))
                    .putExtra("package_uri", Uri.parse("package:" + getPackageName()));
        } else {
            i = new Intent().setComponent(new ComponentName(
                    "com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
                    .putExtra("source_app", getPackageName());
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("Xiaomi settings screen not found, opening app settings");
            openSettingsSafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        }
    }

    private void openSettingsSafe(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("No settings screen: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ status
    private void refreshStatus() {
        if (statusView == null) return;
        try {
            AgentService svc = AgentService.get();
            LinkManager lm = LinkManager.get();
            int ready = lm == null ? 0 : lm.readyCount();
            int total = lm == null ? 0 : lm.snapshot().size();
            List<String> ips = DeviceInfo.ipList();
            StringBuilder sb = new StringBuilder();
            sb.append("Service: ").append(svc != null ? "running" : "stopped").append('\n');
            sb.append("Links: ").append(ready).append(" connected / ").append(total).append(" configured\n");
            sb.append("Device: ").append(cfg.deviceName()).append('\n');
            sb.append("ID: ").append(cfg.instanceId()).append('\n');
            sb.append("IP: ").append(ips.isEmpty() ? "none" : TextUtils.join(", ", ips)).append('\n');
            sb.append("Root: ").append(Root.hasRoot() ? "yes" : "no")
                    .append("   Admin: ").append(DeviceInfo.adminActive(this) ? "yes" : "no")
                    .append("   Owner: ").append(DeviceInfo.deviceOwner(this) ? "yes" : "no").append('\n');
            sb.append("Accessibility: ").append(DeviceInfo.accessibilityEnabled(this) ? "on" : "off")
                    .append("   Notifications: ").append(DeviceInfo.notificationAccess(this) ? "on" : "off").append('\n');
            sb.append("Screen capture: ").append(svc != null && svc.screen().isStreaming() ? "streaming" : "not active");
            statusView.setText(sb.toString());
        } catch (Exception e) {
            statusView.setText("Status error: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------- views
    private LinearLayout page() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(18), dp(14), dp(28));
        root.setBackgroundColor(0xFFF2F5F7);
        return root;
    }

    private ScrollView scroll(View v) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(v, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    private TextView title(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 27);
        t.setTextColor(0xFF102A43);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(4));
        return t;
    }

    private TextView section(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTextColor(0xFF137A6F);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(5));
        return t;
    }

    private TextView body(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTextColor(0xFF334E68);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    private TextView note(String s) {
        TextView t = body(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setTextColor(0xFF627D98);
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextColor(0xFF486581);
        t.setPadding(0, dp(7), 0, 0);
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(13), dp(12), dp(13), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0xFFE1E8ED);
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(9), 0, 0);
        c.setLayoutParams(lp);
        return c;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(4), 0, 0);
        return r;
    }

    private Button button(String text, Runnable r) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button smallButton(String text, Runnable r) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(6), dp(2), dp(6), dp(2));
        b.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private interface CheckHandler {
        void onChanged(boolean checked);
    }

    private CheckBox check(String text, boolean checked, CheckHandler l) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        c.setTextColor(0xFF243B53);
        c.setChecked(checked);
        c.setOnCheckedChangeListener((b, isChecked) -> l.onChanged(isChecked));
        c.setPadding(0, dp(4), 0, dp(4));
        return c;
    }

    private EditText field(String hint, String value, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        e.setSingleLine(true);
        if (password) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        else e.setInputType(InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(5), 0, dp(2));
        e.setLayoutParams(lp);
        return e;
    }

    private View space(int dp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(dp)));
        return v;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
