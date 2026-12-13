package com.vncguard.agent;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

/** Device-admin and device-owner operations. */
public final class DeviceAdminController {
    private DeviceAdminController() {}

    private static DevicePolicyManager dpm(Context c) {
        return (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    public static ComponentName admin(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    public static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        try {
            o.put("admin", DeviceInfo.adminActive(c));
            o.put("device_owner", DeviceInfo.deviceOwner(c));
            o.put("can_lock", DeviceInfo.adminActive(c));
            o.put("can_set_owner", Root.hasRoot());
            o.put("owner_command", "adb shell dpm set-device-owner "
                    + c.getPackageName() + "/.AdminReceiver");
        } catch (Exception ignored) {}
        return o;
    }

    public static JSONObject lock(Context c) {
        JSONObject o = new JSONObject();
        try {
            DevicePolicyManager d = dpm(c);
            if (d != null && d.isAdminActive(admin(c))) {
                d.lockNow();
                o.put("ok", true);
                return o;
            }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null && Build.VERSION.SDK_INT >= 28) {
                boolean ok = svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
                o.put("ok", ok);
                if (!ok) o.put("error", "lock action rejected");
                return o;
            }
            if (Root.hasRoot()) {
                ShellRunner.simple("input keyevent 223", true, 5);
                o.put("ok", true);
                return o;
            }
            o.put("ok", false);
            o.put("error", "enable device admin or accessibility");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject wipe(Context c, String confirm) {
        JSONObject o = new JSONObject();
        try {
            if (!"WIPE".equals(confirm)) throw new Exception("send confirm=WIPE to erase the device");
            DevicePolicyManager d = dpm(c);
            if (d == null || !d.isAdminActive(admin(c))) throw new Exception("device admin is not active");
            d.wipeData(0);
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject reboot(Context c) {
        JSONObject o = new JSONObject();
        try {
            DevicePolicyManager d = dpm(c);
            if (d != null && DeviceInfo.deviceOwner(c)) {
                d.reboot(null);
                o.put("ok", true);
                return o;
            }
            if (Root.hasRoot()) {
                ShellRunner.simple("reboot", true, 5);
                o.put("ok", true);
                return o;
            }
            o.put("ok", false);
            o.put("error", "reboot needs device owner or root");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject setCameraDisabled(Context c, boolean disabled) {
        JSONObject o = new JSONObject();
        try {
            DevicePolicyManager d = dpm(c);
            if (d == null || !d.isAdminActive(admin(c))) throw new Exception("device admin is not active");
            if (!DeviceInfo.deviceOwner(c)) {
                // setCameraDisabled needs MANAGE_DEVICE_POLICY_CAMERA,
                // which only the device owner holds on modern Android.
                o.put("ok", false);
                o.put("error", "disabling cameras needs device owner mode");
                o.put("command", "adb shell dpm set-device-owner " + c.getPackageName() + "/.AdminReceiver");
                return o;
            }
            d.setCameraDisabled(admin(c), disabled);
            o.put("ok", true);
            o.put("camera_disabled", disabled);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject setUninstallBlocked(Context c, boolean blocked) {
        JSONObject o = new JSONObject();
        try {
            DevicePolicyManager d = dpm(c);
            if (d == null || !DeviceInfo.deviceOwner(c)) throw new Exception("device owner mode is required");
            d.setUninstallBlocked(admin(c), c.getPackageName(), blocked);
            o.put("ok", true);
            o.put("blocked", blocked);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static Intent addAdminIntent(Context c) {
        Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(c));
        i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "VNC Guard uses device admin for remote lock, wipe and camera control. The parent password is required to disable it.");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** Try to become device owner. Android only allows this from adb or root. */
    public static JSONObject setDeviceOwner(Context c) {
        JSONObject o = new JSONObject();
        try {
            String pkg = c.getPackageName();
            String comp = pkg + "/.AdminReceiver";
            DevicePolicyManager d = dpm(c);
            if (d != null && d.isDeviceOwnerApp(pkg)) {
                o.put("ok", true);
                o.put("device_owner", true);
                o.put("already", true);
                return o;
            }
            if (!Root.hasRoot()) {
                o.put("ok", false);
                o.put("device_owner", false);
                o.put("needs_root", true);
                o.put("error", "Device owner can only be granted from adb or root, once, "
                        + "while the phone has no accounts.");
                o.put("command", "adb shell dpm set-device-owner " + comp);
                o.put("instructions", deviceOwnerInstructions());
                return o;
            }
            // Root: run dpm as the shell user, which owns MANAGE_DEVICE_ADMINS.
            String out = ShellRunner.simple(
                    "dpm set-device-owner " + comp + " 2>&1 || "
                            + "su 2000 -c 'dpm set-device-owner " + comp + "' 2>&1", true, 45);
            boolean now = d != null && d.isDeviceOwnerApp(pkg);
            o.put("ok", now);
            o.put("device_owner", now);
            o.put("output", out == null ? "" : out.trim());
            if (!now) {
                o.put("error", firstLine(out));
                o.put("command", "adb shell dpm set-device-owner " + comp);
            }
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", e.getMessage() == null ? "device owner failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return o;
    }

    /** Give up device ownership (only the owner app can do this). */
    public static JSONObject clearDeviceOwner(Context c) {
        JSONObject o = new JSONObject();
        try {
            String pkg = c.getPackageName();
            DevicePolicyManager d = dpm(c);
            if (d == null || !d.isDeviceOwnerApp(pkg)) {
                o.put("ok", false);
                o.put("error", "this app is not the device owner");
                return o;
            }
            d.clearDeviceOwnerApp(pkg);
            o.put("ok", true);
            o.put("device_owner", false);
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", e.getMessage() == null ? "clear failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return o;
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("java.")) return t;
        }
        return s.trim();
    }

    public static String deviceOwnerInstructions() {
        return "Device owner (optional, strongest protection):\n"
                + "Android only allows this once, from a computer, while the phone\n"
                + "has no accounts (Settings > Accounts: remove Google/WhatsApp/etc.).\n"
                + "1. Enable Developer options > USB debugging and connect USB.\n"
                + "2. Run on the computer:\n"
                + "   adb shell dpm set-device-owner com.vncguard.agent/.AdminReceiver\n"
                + "   (if it says the user already has an owner, try: --user 0)\n"
                + "3. Re-add the accounts afterwards.\n"
                + "Device owner adds: unblockable uninstall protection, silent APK\n"
                + "install, reboot, and camera/status-bar policies. On a rooted phone\n"
                + "the app can run this command itself.\n"
                + "Without device owner the app still works, with the accessibility\n"
                + "uninstall guard.";
    }
}
