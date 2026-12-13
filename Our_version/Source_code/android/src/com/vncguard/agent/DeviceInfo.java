package com.vncguard.agent;

import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Device inventory used by the controller and the setup screen. */
public final class DeviceInfo {
    private DeviceInfo() {}

    public static JSONObject json(Context c) {
        JSONObject o = new JSONObject();
        try {
            Config cfg = Config.get(c);
            o.put("name", cfg.deviceName());
            o.put("instance", cfg.instanceId());
            o.put("model", safe(Build.MODEL));
            o.put("manufacturer", safe(Build.MANUFACTURER));
            o.put("brand", safe(Build.BRAND));
            o.put("device", safe(Build.DEVICE));
            o.put("product", safe(Build.PRODUCT));
            o.put("hardware", safe(Build.HARDWARE));
            o.put("android", safe(Build.VERSION.RELEASE));
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("security_patch", Build.VERSION.SDK_INT >= 23 ? safe(Build.VERSION.SECURITY_PATCH) : "");
            o.put("fingerprint", safe(Build.FINGERPRINT));
            o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
            o.put("app_version", appVersion(c));
            o.put("package", c.getPackageName());
            o.put("android_id", safe(Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID)));
            o.put("uptime", SystemClock.elapsedRealtime() / 1000);
            o.put("time", System.currentTimeMillis());
            o.put("root", Root.hasRoot());
            o.put("admin", adminActive(c));
            o.put("accessibility", accessibilityEnabled(c));
            o.put("notification_access", notificationAccess(c));
            o.put("usage_access", usageAccess(c));
            o.put("all_files", allFiles(c));
            o.put("screen", screenJson(c));
            o.put("battery", batteryJson(c));
            o.put("storage", storageJson());
            o.put("memory", memoryJson(c));
            o.put("network", networkJson(c));
            o.put("ips", ips());
            o.put("perms", Perms.json(c));
        } catch (Exception e) {
            Logx.e("DeviceInfo", "json", e);
        }
        return o;
    }

    private static String safe(String s) { return s == null ? "" : s; }

    public static String appVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    public static int[] screenSize(Context c) {
        try {
            DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                DisplayMetrics m = new DisplayMetrics();
                d.getRealMetrics(m);
                if (m.widthPixels > 0 && m.heightPixels > 0) {
                    return new int[]{m.widthPixels, m.heightPixels, m.densityDpi};
                }
            }
        } catch (Exception ignored) {}
        DisplayMetrics m = c.getResources().getDisplayMetrics();
        return new int[]{m.widthPixels, m.heightPixels, m.densityDpi};
    }

    public static int rotation(Context c) {
        try {
            DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            return d == null ? 0 : d.getRotation();
        } catch (Exception e) {
            return 0;
        }
    }

    private static JSONObject screenJson(Context c) {
        JSONObject o = new JSONObject();
        try {
            int[] s = screenSize(c);
            o.put("w", s[0]);
            o.put("h", s[1]);
            o.put("dpi", s[2]);
            o.put("rotation", rotation(c));
            o.put("locked", ((KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE)).isKeyguardLocked());
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject batteryJson(Context c) {
        JSONObject o = new JSONObject();
        try {
            Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                o.put("level", scale > 0 ? Math.round(level * 100f / scale) : -1);
                o.put("status", b.getIntExtra(BatteryManager.EXTRA_STATUS, -1));
                o.put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
                o.put("temperature", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
                o.put("voltage", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
                o.put("health", b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0));
            }
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject storageJson() {
        JSONObject o = new JSONObject();
        try {
            File f = Environment.getExternalStorageDirectory();
            StatFs s = new StatFs(f.getAbsolutePath());
            long block = s.getBlockSizeLong();
            o.put("total", s.getBlockCountLong() * block);
            o.put("free", s.getAvailableBlocksLong() * block);
            o.put("path", f.getAbsolutePath());
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject memoryJson(Context c) {
        JSONObject o = new JSONObject();
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            o.put("total", mi.totalMem);
            o.put("avail", mi.availMem);
            o.put("low", mi.lowMemory);
            o.put("threshold", mi.threshold);
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject networkJson(Context c) {
        JSONObject o = new JSONObject();
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm.getActiveNetworkInfo();
            o.put("connected", ni != null && ni.isConnected());
            o.put("type", ni == null ? "none" : ni.getTypeName());
            o.put("metered", cm.isActiveNetworkMetered());
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                try { o.put("wifi", wm.getConnectionInfo() == null ? "" : safe(wm.getConnectionInfo().getSSID())); }
                catch (Exception ignored) {}
            }
            TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                try { o.put("operator", safe(tm.getNetworkOperatorName())); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return o;
    }

    public static JSONArray ips() {
        JSONArray a = new JSONArray();
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : ifs) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address) a.put(addr.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return a;
    }

    public static boolean adminActive(Context c) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isAdminActive(new ComponentName(c, AdminReceiver.class));
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean deviceOwner(Context c) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isDeviceOwnerApp(c.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean accessibilityEnabled(Context c) {
        try {
            int enabled = Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String list = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null) return false;
            String me = c.getPackageName() + "/" + GuardAccessibilityService.class.getName();
            String me2 = c.getPackageName() + "/.GuardAccessibilityService";
            return list.contains(me) || list.contains(me2);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean notificationAccess(Context c) {
        try {
            String flat = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
            if (flat == null) return false;
            return flat.contains(c.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean usageAccess(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 21) return false;
            android.app.AppOpsManager ops = (android.app.AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            int mode = ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), c.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean allFiles(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
            return c.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hasLocation(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean locationEnabled(Context c) {
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            return lm != null && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        } catch (Exception e) {
            return false;
        }
    }

    public static String packageLabel(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(ai).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    /** Xiaomi/Redmi/POCO (MIUI/HyperOS) detection for OEM-specific setup guidance. */
    public static boolean isXiaomi(Context c) {
        String[] fields = {Build.MANUFACTURER, Build.BRAND, Build.FINGERPRINT};
        for (String f : fields) {
            if (f == null) continue;
            String v = f.toLowerCase(java.util.Locale.US);
            if (v.contains("xiaomi") || v.contains("redmi") || v.contains("poco") || v.contains("miui")) {
                return true;
            }
        }
        return false;
    }

    /**
     * MIUI autostart AppOp (10008), or null when it cannot be read.
     * "Ignore" here means HyperOS will not start the app after boot or
     * after its process is killed until the user allows autostart in the
     * MIUI security center — the AOSP battery exemption alone is not
     * enough on Xiaomi devices.
     */
    public static Boolean miuiAutostartAllowed(Context c) {
        if (!isXiaomi(c)) return null;
        try {
            android.app.AppOpsManager ops = (android.app.AppOpsManager)
                    c.getSystemService(Context.APP_OPS_SERVICE);
            // The int-op overload is hidden API; reflect it (diagnostics
            // only — a refusal just means "unknown" in the UI).
            java.lang.reflect.Method m = android.app.AppOpsManager.class.getMethod(
                    "checkOpNoThrow", int.class, int.class, String.class);
            int mode = (Integer) m.invoke(ops, 10008, android.os.Process.myUid(), c.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable e) {
            return null;
        }
    }

    public static boolean canInstall(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 26) return c.getPackageManager().canRequestPackageInstalls();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String openSettingsAction(Context c, String action) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return "ok";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    public static List<String> ipList() {
        List<String> out = new ArrayList<>();
        JSONArray a = ips();
        for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
        return out;
    }
}
