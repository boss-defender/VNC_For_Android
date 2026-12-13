package com.vncguard.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONObject;

/** Permission status helper shared by the UI and the controller. */
public final class Perms {
    private Perms() {}

    public static boolean granted(Context c, String permission) {
        try {
            return c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    public static JSONObject json(Context c) {
        JSONObject o = new JSONObject();
        try {
            o.put("camera", granted(c, android.Manifest.permission.CAMERA));
            o.put("sms", granted(c, android.Manifest.permission.READ_SMS));
            o.put("send_sms", granted(c, android.Manifest.permission.SEND_SMS));
            o.put("contacts", granted(c, android.Manifest.permission.READ_CONTACTS));
            o.put("call_log", granted(c, android.Manifest.permission.READ_CALL_LOG));
            o.put("phone", granted(c, android.Manifest.permission.READ_PHONE_STATE));
            o.put("location", DeviceInfo.hasLocation(c));
            o.put("background_location", Build.VERSION.SDK_INT < 29
                    || granted(c, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION));
            o.put("notifications", Build.VERSION.SDK_INT < 33
                    || granted(c, android.Manifest.permission.POST_NOTIFICATIONS));
            o.put("all_files", DeviceInfo.allFiles(c));
            o.put("install", DeviceInfo.canInstall(c));
            o.put("admin", DeviceInfo.adminActive(c));
            boolean owner = DeviceInfo.deviceOwner(c);
            o.put("device_owner", owner);
            if (!owner) {
                // Android only grants this from adb/root, on a phone with no
                // accounts; say so instead of leaving a bare false.
                o.put("device_owner_command",
                        "adb shell dpm set-device-owner com.vncguard.agent/.AdminReceiver");
            }
            o.put("accessibility", DeviceInfo.accessibilityEnabled(c));
            // Setting-enabled is not the same as connected: OEMs (and the
            // Android 13+ restricted-settings gate for sideloaded apps)
            // can leave the toggle on while the service never binds.
            o.put("accessibility_connected", GuardAccessibilityService.isRunning());
            o.put("notification_access", DeviceInfo.notificationAccess(c));
            o.put("usage_access", DeviceInfo.usageAccess(c));
            o.put("overlay", canOverlay(c));
            o.put("write_settings", Build.VERSION.SDK_INT < 23
                    || android.provider.Settings.System.canWrite(c));
            Boolean autostart = DeviceInfo.miuiAutostartAllowed(c);
            if (autostart != null) o.put("miui_autostart", autostart);
        } catch (Exception ignored) {}
        return o;
    }

    public static boolean canOverlay(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            return android.provider.Settings.canDrawOverlays(c);
        } catch (Exception e) {
            return false;
        }
    }
}
