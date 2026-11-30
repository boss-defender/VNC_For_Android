package com.vncguard.agent;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SmsManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

/** SMS read/send and a lightweight new-message observer. */
public final class SmsStore {
    private SmsStore() {}

    public static JSONObject list(Context c, int limit, int offset, String box) {
        JSONObject out = new JSONObject();
        JSONArray a = new JSONArray();
        Cursor cur = null;
        try {
            Uri uri = Uri.parse("content://sms");
            String b = box == null ? "all" : box.toLowerCase();
            if ("inbox".equals(b)) uri = Uri.parse("content://sms/inbox");
            else if ("sent".equals(b)) uri = Uri.parse("content://sms/sent");
            else if ("draft".equals(b)) uri = Uri.parse("content://sms/draft");
            String[] proj = {"_id", "address", "body", "date", "type", "read", "person", "subject"};
            String sort = "date DESC";
            boolean limited = true;
            try {
                cur = c.getContentResolver().query(uri, proj, null, null,
                        sort + " LIMIT " + Math.max(1, limit) + " OFFSET " + Math.max(0, offset));
            } catch (Exception e) {
                limited = false;
                cur = c.getContentResolver().query(uri, proj, null, null, sort);
            }
            if (cur == null) throw new Exception("SMS provider unavailable");
            int skipped = 0;
            int n = 0;
            while (cur.moveToNext()) {
                if (!limited && skipped++ < offset) continue;
                if (n++ >= limit) break;
                JSONObject o = new JSONObject();
                o.put("id", cur.getLong(0));
                o.put("address", cur.getString(1) == null ? "" : cur.getString(1));
                String body = cur.getString(2);
                o.put("body", body == null ? "" : (body.length() > 4000 ? body.substring(0, 4000) : body));
                o.put("date", cur.getLong(3));
                o.put("type", cur.getInt(4));
                o.put("read", cur.getInt(5) == 1);
                o.put("person", cur.getString(6) == null ? "" : cur.getString(6));
                o.put("subject", cur.getString(7) == null ? "" : cur.getString(7));
                a.put(o);
            }
            out.put("ok", true);
            out.put("messages", a);
            out.put("count", a.length());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
        } finally {
            if (cur != null) try { cur.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    public static JSONObject send(Context c, String to, String body) {
        JSONObject out = new JSONObject();
        try {
            if (to == null || to.isEmpty()) throw new Exception("missing recipient");
            SmsManager sm = SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(body == null ? "" : body);
            if (parts.size() > 1) sm.sendMultipartTextMessage(to, null, parts, null, null);
            else sm.sendTextMessage(to, null, body == null ? "" : body, null, null);
            out.put("ok", true);
            out.put("parts", parts.size());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    public static int unread(Context c) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(Uri.parse("content://sms/inbox"),
                    new String[]{"_id"}, "read=0", null, null);
            return cur == null ? 0 : cur.getCount();
        } catch (Exception e) {
            return 0;
        } finally {
            if (cur != null) try { cur.close(); } catch (Exception ignored) {}
        }
    }

    public static final class Observer extends ContentObserver {
        public interface Callback { void onNew(JSONArray messages); }
        private final Context c;
        private final Callback cb;
        private long lastId = -1;
        private long lastAt = 0;

        public Observer(Context c, Callback cb) {
            super(new Handler(Looper.getMainLooper()));
            this.c = c.getApplicationContext();
            this.cb = cb;
        }

        public void start() {
            try {
                lastId = maxId();
                c.getContentResolver().registerContentObserver(Uri.parse("content://sms"), true, this);
            } catch (Exception e) {
                Logx.w("SMS", "observer start: " + e.getMessage());
            }
        }

        public void stop() {
            try { c.getContentResolver().unregisterContentObserver(this); } catch (Exception ignored) {}
        }

        private long maxId() {
            Cursor cur = null;
            try {
                cur = c.getContentResolver().query(Uri.parse("content://sms"), new String[]{"_id"},
                        null, null, "_id DESC LIMIT 1");
                if (cur != null && cur.moveToFirst()) return cur.getLong(0);
            } catch (Exception ignored) {
            } finally {
                if (cur != null) try { cur.close(); } catch (Exception ignored) {}
            }
            return 0;
        }

        @Override public void onChange(boolean selfChange) {
            long now = System.currentTimeMillis();
            if (now - lastAt < 1500) return;
            lastAt = now;
            Cursor cur = null;
            try {
                cur = c.getContentResolver().query(Uri.parse("content://sms"),
                        new String[]{"_id", "address", "body", "date", "type", "read"},
                        "_id > ?", new String[]{String.valueOf(lastId)}, "_id ASC LIMIT 20");
                JSONArray a = new JSONArray();
                if (cur != null) {
                    while (cur.moveToNext()) {
                        long id = cur.getLong(0);
                        lastId = Math.max(lastId, id);
                        JSONObject o = new JSONObject();
                        o.put("id", id);
                        o.put("address", cur.getString(1) == null ? "" : cur.getString(1));
                        String body = cur.getString(2);
                        o.put("body", body == null ? "" : (body.length() > 4000 ? body.substring(0, 4000) : body));
                        o.put("date", cur.getLong(3));
                        o.put("type", cur.getInt(4));
                        o.put("read", cur.getInt(5) == 1);
                        a.put(o);
                    }
                }
                if (a.length() > 0 && cb != null) cb.onNew(a);
            } catch (Exception e) {
                Logx.w("SMS", "observer: " + e.getMessage());
            } finally {
                if (cur != null) try { cur.close(); } catch (Exception ignored) {}
            }
        }
    }
}
