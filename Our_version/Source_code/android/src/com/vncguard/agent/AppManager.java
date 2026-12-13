package com.vncguard.agent;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Installed apps, silent root/device-owner install, and uninstall. */
public final class AppManager {
    private AppManager() {}

    public static JSONObject list(Context c, int limit, boolean icons) {
        JSONObject out = new JSONObject();
        JSONArray a = new JSONArray();
        try {
            PackageManager pm = c.getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            apps.sort(Comparator.comparing(o -> {
                try { return pm.getApplicationLabel(o).toString().toLowerCase(); }
                catch (Exception e) { return o.packageName; }
            }));
            int n = 0;
            for (ApplicationInfo ai : apps) {
                if (n++ >= Math.max(1, Math.min(limit, 5000))) break;
                JSONObject o = new JSONObject();
                try {
                    o.put("package", ai.packageName);
                    o.put("label", pm.getApplicationLabel(ai).toString());
                    o.put("system", (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                    o.put("enabled", ai.enabled);
                    o.put("uid", ai.uid);
                    o.put("target_sdk", ai.targetSdkVersion);
                    try {
                        android.content.pm.PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
                        o.put("version", pi.versionName == null ? "" : pi.versionName);
                        o.put("version_code", Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode);
                        o.put("first_install", pi.firstInstallTime);
                        o.put("last_update", pi.lastUpdateTime);
                    } catch (Exception ignored) {}
                    if (icons) {
                        try {
                            Drawable d = pm.getApplicationIcon(ai);
                            Bitmap b = drawableToBitmap(d, 48);
                            if (b != null) {
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                b.compress(Bitmap.CompressFormat.PNG, 90, bos);
                                b.recycle();
                                o.put("icon_b64", Crypto.b64(bos.toByteArray()));
                            }
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {}
                a.put(o);
            }
            out.put("ok", true);
            out.put("apps", a);
            out.put("count", a.length());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    private static Bitmap drawableToBitmap(Drawable d, int size) {
        try {
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                return Bitmap.createScaledBitmap(((BitmapDrawable) d).getBitmap(), size, size, true);
            }
            Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(b);
            d.setBounds(0, 0, size, size);
            d.draw(canvas);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONObject details(Context c, String pkg) {
        JSONObject o = new JSONObject();
        try {
            PackageManager pm = c.getPackageManager();
            android.content.pm.PackageInfo pi = pm.getPackageInfo(pkg, 0);
            o.put("ok", true);
            o.put("package", pkg);
            o.put("label", pm.getApplicationLabel(pi.applicationInfo).toString());
            o.put("version", pi.versionName == null ? "" : pi.versionName);
            o.put("version_code", Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode);
            o.put("uid", pi.applicationInfo.uid);
            o.put("system", (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
            o.put("enabled", pi.applicationInfo.enabled);
            o.put("data_dir", pi.applicationInfo.dataDir);
            o.put("source_dir", pi.applicationInfo.sourceDir);
            o.put("target_sdk", pi.applicationInfo.targetSdkVersion);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject install(Context c, String path) {
        JSONObject o = new JSONObject();
        try {
            File apk = FileManager.resolve(c, path, false);
            if (!apk.isFile()) throw new Exception("APK not found: " + apk.getAbsolutePath());
            if (!apk.getName().toLowerCase().endsWith(".apk")) throw new Exception("not an .apk file");
            if (Root.hasRoot()) {
                String q = "'" + apk.getAbsolutePath().replace("'", "'\\''") + "'";
                String out = ShellRunner.simple("pm install -r -d " + q, true, 180);
                o.put("method", "root");
                o.put("output", out);
                o.put("ok", out.toLowerCase().contains("success"));
                if (!o.optBoolean("ok")) o.put("error", "pm install did not report success");
                return o;
            }
            if (DeviceInfo.deviceOwner(c)) {
                return installSession(c, apk);
            }
            File dir = new File(c.getCacheDir(), "apk");
            if (!dir.exists()) dir.mkdirs();
            File copy = new File(dir, "install-" + System.currentTimeMillis() + ".apk");
            copyFile(apk, copy);
            Uri uri = ApkProvider.uriFor(c, copy);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(i);
            o.put("ok", true);
            o.put("method", "prompt");
            o.put("note", "the installer is open on the device; tap Install");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static JSONObject installSession(Context c, File apk) {
        JSONObject o = new JSONObject();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>("");
        String action = c.getPackageName() + ".INSTALL_STATUS";
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
                String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                result.set(status + ":" + (msg == null ? "" : msg));
                done.countDown();
            }
        };
        try {
            PackageManager pm = c.getPackageManager();
            PackageInstaller installer = pm.getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            }
            int id = installer.createSession(params);
            PackageInstaller.Session session = installer.openSession(id);
            try {
                OutputStream out = session.openWrite("base.apk", 0, apk.length());
                try {
                    copyFile(apk, out);
                    session.fsync(out);
                } finally {
                    try { out.close(); } catch (Exception ignored) {}
                }
            } finally {
                try { session.close(); } catch (Exception ignored) {}
            }
            IntentFilter filter = new IntentFilter(action);
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else c.registerReceiver(receiver, filter);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            Intent status = new Intent(action).setPackage(c.getPackageName());
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(c, id, status, flags);
            session.commit(pi.getIntentSender());
            done.await(180, TimeUnit.SECONDS);
            try { c.unregisterReceiver(receiver); } catch (Exception ignored) {}
            String r = result.get();
            o.put("method", "session");
            o.put("output", r);
            o.put("ok", r.startsWith(PackageInstaller.STATUS_SUCCESS + ":"));
            if (!o.optBoolean("ok")) o.put("error", r);
        } catch (Exception e) {
            try { c.unregisterReceiver(receiver); } catch (Exception ignored) {}
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject uninstall(Context c, String pkg) {
        JSONObject o = new JSONObject();
        try {
            if (pkg == null || pkg.isEmpty()) throw new Exception("missing package");
            if (pkg.equals(c.getPackageName())) throw new Exception("refusing to uninstall the agent itself");
            if (Root.hasRoot()) {
                String out = ShellRunner.simple("pm uninstall --user 0 '" + pkg.replace("'", "'\\''") + "'", true, 120);
                o.put("method", "root");
                o.put("output", out);
                o.put("ok", out.toLowerCase().contains("success"));
                if (!o.optBoolean("ok")) o.put("error", "pm uninstall did not report success");
                return o;
            }
            if (DeviceInfo.deviceOwner(c)) {
                PackageInstaller installer = c.getPackageManager().getPackageInstaller();
                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<String> result = new AtomicReference<>("");
                String action = c.getPackageName() + ".UNINSTALL_STATUS";
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override public void onReceive(Context context, Intent intent) {
                        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
                        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                        result.set(status + ":" + (msg == null ? "" : msg));
                        done.countDown();
                    }
                };
                IntentFilter filter = new IntentFilter(action);
                if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
                else c.registerReceiver(receiver, filter);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(c, 77,
                        new Intent(action).setPackage(c.getPackageName()), flags);
                installer.uninstall(pkg, pi.getIntentSender());
                done.await(120, TimeUnit.SECONDS);
                try { c.unregisterReceiver(receiver); } catch (Exception ignored) {}
                String r = result.get();
                o.put("method", "session");
                o.put("output", r);
                o.put("ok", r.startsWith(PackageInstaller.STATUS_SUCCESS + ":"));
                if (!o.optBoolean("ok")) o.put("error", r);
                return o;
            }
            Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            o.put("ok", true);
            o.put("method", "prompt");
            o.put("note", "the uninstall screen is open on the device");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject open(Context c, String pkg) {
        JSONObject o = new JSONObject();
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) throw new Exception("no launch intent");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject forceStop(Context c, String pkg) {
        JSONObject o = new JSONObject();
        try {
            if (Root.hasRoot()) {
                ShellRunner.simple("am force-stop '" + pkg.replace("'", "'\\''") + "'", true, 20);
                o.put("ok", true);
                o.put("method", "root");
                return o;
            }
            android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            am.killBackgroundProcesses(pkg);
            o.put("ok", true);
            o.put("method", "killBackgroundProcesses");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject setEnabled(Context c, String pkg, boolean enabled) {
        JSONObject o = new JSONObject();
        try {
            if (Root.hasRoot()) {
                String cmd = "pm " + (enabled ? "enable" : "disable") + " '" + pkg.replace("'", "'\\''") + "'";
                o.put("output", ShellRunner.simple(cmd, true, 30));
                o.put("ok", true);
                o.put("method", "root");
                return o;
            }
            o.put("ok", false);
            o.put("error", "enabling/disabling apps needs root");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            copyFile(in, out);
        }
    }

    private static void copyFile(File from, OutputStream out) throws Exception {
        try (InputStream in = new FileInputStream(from)) {
            copyFile(in, out);
        }
    }

    private static void copyFile(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[256 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }
}
