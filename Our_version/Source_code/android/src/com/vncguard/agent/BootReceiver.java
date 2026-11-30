package com.vncguard.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Starts the agent after boot, package update, unlock, or a scheduled restart. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : String.valueOf(intent.getAction());
        Logx.d("Boot", "received " + action);
        try {
            if (AgentService.ACTION_STOP.equals(action)) return;
            Config cfg = Config.get(context);
            if (!cfg.hasPassword()) return;
            if (!cfg.autoStart() && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                // Autostart was turned off: drop a pending watchdog too.
                if (AgentService.ACTION_WATCHDOG.equals(action)) AgentService.cancelWatchdog(context);
                return;
            }
            if (AgentService.ACTION_WATCHDOG.equals(action)) {
                // One-shot alarm: re-arm it on every delivery, then revive the
                // service only when the process is gone.
                AgentService.scheduleWatchdog(context);
                if (AgentService.get() != null) return;
            } else if (AgentService.get() != null) {
                // Already running (e.g. USER_PRESENT on every unlock): skip
                // the redundant start, which may be blocked in the background
                // on Android 12+ anyway.
                return;
            }
            startAgent(context);
        } catch (Exception e) {
            Logx.w("Boot", "start: " + e.getMessage());
        }
    }

    public static void startAgent(Context context) {
        try {
            Intent i = new Intent(context, AgentService.class).setAction(AgentService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
            else context.startService(i);
        } catch (Exception e) {
            Logx.e("Boot", "startAgent", e);
        }
    }
}
