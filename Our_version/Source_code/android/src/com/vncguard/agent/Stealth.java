package com.vncguard.agent;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;

/** Hidden launcher icon and notification helpers. */
public final class Stealth {
    public static final String CH_SERVICE = "service";
    public static final String CH_ALERTS = "alerts";
    public static final int ID_SERVICE = 1001;
    public static final int ID_ALERT = 1003;

    private Stealth() {}

    public static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        // A neutral channel name keeps the app name out of the notification
        // settings list.  Importance MIN makes the mandatory foreground
        // notice silent and collapsed.
        NotificationChannel svc = new NotificationChannel(CH_SERVICE, "System service", NotificationManager.IMPORTANCE_MIN);
        svc.setDescription("Background service");
        svc.setShowBadge(false);
        svc.setSound(null, null);
        svc.enableVibration(false);
        svc.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(svc);
        NotificationChannel alerts = new NotificationChannel(CH_ALERTS, "VNC Guard alerts", NotificationManager.IMPORTANCE_DEFAULT);
        alerts.setShowBadge(true);
        nm.createNotificationChannel(alerts);
    }

    public static PendingIntent openIntent(Context c, int requestCode) {
        Intent i = new Intent(c, SetupActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(c, requestCode, i, flags);
    }

    public static Notification serviceNotification(Context c, String text) {
        ensureChannels(c);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(c, CH_SERVICE);
        else b = new Notification.Builder(c);
        boolean stealth = Config.get(c).stealth();
        b.setSmallIcon(stealth ? R.drawable.ic_stat_blank : R.drawable.ic_stat_24)
                .setContentTitle(stealth ? "System service" : "VNC Guard")
                .setContentText(stealth ? "Running" : text)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setContentIntent(openIntent(c, 1))
                .setPriority(Notification.PRIORITY_MIN)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setCategory(Notification.CATEGORY_SERVICE);
        // The channel is silent; these keep pre-26 devices quiet too.
        b.setSound(null).setVibrate(null).setDefaults(0);
        if (Build.VERSION.SDK_INT >= 21) b.setColor(0xFF1F6F68);
        return b.build();
    }

    public static void alert(Context c, String title, String text, PendingIntent pi) {
        ensureChannels(c);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(c, CH_ALERTS);
        else b = new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_stat_24)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(Notification.PRIORITY_HIGH);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_ALERT, b.build());
    }

    public static void cancelAlert(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ID_ALERT);
        } catch (Exception ignored) {}
    }

    public static void setIconHidden(Context c, boolean hidden) {
        try {
            ComponentName launcher = new ComponentName(c, LauncherActivity.class);
            PackageManager pm = c.getPackageManager();
            pm.setComponentEnabledSetting(launcher,
                    hidden ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            Config.get(c).setHideIcon(hidden);
            nudgeLauncher(c);   // refresh the cached app list in both directions
            Logx.d("Stealth", "launcher icon hidden=" + hidden);
        } catch (Exception e) {
            Logx.e("Stealth", "setIconHidden", e);
        }
    }

    /** True when the launcher component is actually disabled (not just the pref). */
    public static boolean isIconHidden(Context c) {
        try {
            int st = c.getPackageManager().getComponentEnabledSetting(
                    new ComponentName(c, LauncherActivity.class));
            return st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Exception e) {
            return false;
        }
    }

    /** Re-apply the hidden state after an app update or a reboot. */
    public static void applyIconState(Context c) {
        if (Config.get(c).hideIcon() && !isIconHidden(c)) setIconHidden(c, true);
    }

    /**
     * Ask the launcher to rebuild its app list.  Many OEM launchers cache
     * disabled components until the next process start, so the icon appears
     * to survive "Hide launcher icon" until a reboot.  Killing the (currently
     * background) launcher is best-effort; if the system refuses, the icon
     * disappears on the next launcher restart.
     */
    private static void nudgeLauncher(Context c) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            if (ri != null && ri.activityInfo != null) {
                String pkg = ri.activityInfo.packageName;
                if (pkg != null && !pkg.equals(c.getPackageName())) am.killBackgroundProcesses(pkg);
            }
            // HyperOS/MIUI launchers do not always resolve as the default HOME
            // in every profile; kill the known package too.  Best effort.
            am.killBackgroundProcesses("com.miui.home");
        } catch (Exception ignored) {
            // The launcher refreshes on its own eventually.
        }
    }

    /** Public retry for the "icon still visible" case; returns after nudging. */
    public static void refreshLauncher(Context c) {
        nudgeLauncher(c);
    }

    /** True when Android settings suppress the mandatory service notice. */
    public static boolean serviceNotificationHidden(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (!nm.areNotificationsEnabled()) return true;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = nm.getNotificationChannel(CH_SERVICE);
                return ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static void refreshServiceNotification(Context c) {
        try {
            AgentService svc = AgentService.get();
            if (svc != null) svc.refreshNotification();
        } catch (Exception ignored) {}
    }
}
