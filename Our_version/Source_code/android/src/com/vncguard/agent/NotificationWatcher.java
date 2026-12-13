package com.vncguard.agent;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Forwards posted notifications to the controller and keeps a small history. */
public final class NotificationWatcher extends NotificationListenerService {
    private static final int MAX = 200;
    private static final ArrayDeque<JSONObject> RECENT = new ArrayDeque<>();
    private static final Object LOCK = new Object();
    private static volatile NotificationWatcher INSTANCE;

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        INSTANCE = this;
        Logx.d("Notifications", "listener connected");
        // Seed the history from currently active notifications: RECENT is
        // in-memory only, so after a process restart (common under OEM
        // battery managers) the snapshot was empty even though the shade
        // was full.
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                synchronized (LOCK) {
                    for (StatusBarNotification sbn : active) {
                        if (sbn == null || getPackageName().equals(sbn.getPackageName())) continue;
                        RECENT.addLast(toJson(sbn));
                        while (RECENT.size() > MAX) RECENT.removeFirst();
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            AgentService.broadcastEvent("notification_access", new JSONObject().put("enabled", true));
        } catch (Exception ignored) {}
    }

    @Override public void onListenerDisconnected() {
        if (INSTANCE == this) INSTANCE = null;
        super.onListenerDisconnected();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            if (getPackageName().equals(sbn.getPackageName())) return;
            JSONObject o = toJson(sbn);
            synchronized (LOCK) {
                RECENT.addFirst(o);
                while (RECENT.size() > MAX) RECENT.removeLast();
            }
            AgentService.broadcastEvent("notification", o);
        } catch (Exception e) {
            Logx.w("Notifications", "post: " + e.getMessage());
        }
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("key", sbn.getKey());
            o.put("package", sbn.getPackageName());
            o.put("removed", true);
            AgentService.broadcastEvent("notification_removed", o);
        } catch (Exception ignored) {}
    }

    private JSONObject toJson(StatusBarNotification sbn) {
        JSONObject o = new JSONObject();
        try {
            Notification n = sbn.getNotification();
            Bundle ex = n.extras;
            o.put("key", sbn.getKey());
            o.put("package", sbn.getPackageName());
            o.put("app", DeviceInfo.packageLabel(this, sbn.getPackageName()));
            o.put("id", sbn.getId());
            o.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
            o.put("post_time", sbn.getPostTime());
            o.put("when", n.when);
            o.put("category", n.category == null ? "" : n.category);
            o.put("priority", n.priority);
            o.put("visibility", n.visibility);
            o.put("ongoing", sbn.isOngoing());
            o.put("clearable", sbn.isClearable());
            o.put("title", trim(ex.getCharSequence(Notification.EXTRA_TITLE)));
            o.put("text", trim(ex.getCharSequence(Notification.EXTRA_TEXT)));
            o.put("big_text", trim(ex.getCharSequence(Notification.EXTRA_BIG_TEXT)));
            o.put("sub_text", trim(ex.getCharSequence(Notification.EXTRA_SUB_TEXT)));
            o.put("progress", n.extras.getInt(Notification.EXTRA_PROGRESS, -1));
            o.put("progress_max", n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1));
        } catch (Exception ignored) {}
        return o;
    }

    private static String trim(CharSequence s) {
        if (s == null) return "";
        String v = s.toString();
        return v.length() > 2000 ? v.substring(0, 2000) : v;
    }

    public static JSONArray snapshot(int limit) {
        JSONArray a = new JSONArray();
        int cap = Math.max(1, Math.min(limit, MAX));
        java.util.Set<String> seen = new java.util.HashSet<>();
        synchronized (LOCK) {
            for (JSONObject o : RECENT) {
                if (a.length() >= cap) break;
                seen.add(o.optString("key", ""));
                a.put(o);
            }
        }
        // Merge still-active notifications the history missed since the
        // last restart (or that arrived while the listener was unbound).
        NotificationWatcher svc = INSTANCE;
        if (svc != null && a.length() < cap) {
            try {
                StatusBarNotification[] active = svc.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) {
                        if (a.length() >= cap) break;
                        if (sbn == null || svc.getPackageName().equals(sbn.getPackageName())) continue;
                        if (seen.contains(sbn.getKey())) continue;
                        a.put(svc.toJson(sbn));
                    }
                }
            } catch (Exception ignored) {}
        }
        return a;
    }

    public static boolean dismiss(String key) {
        if (key == null || key.isEmpty()) return false;
        NotificationWatcher svc = INSTANCE;
        if (svc == null) return false;
        try {
            svc.cancelNotification(key);
            return true;
        } catch (Exception e) {
            Logx.w("Notifications", "dismiss: " + e.getMessage());
            return false;
        }
    }

    public static void clearHistory() {
        synchronized (LOCK) { RECENT.clear(); }
    }
}
