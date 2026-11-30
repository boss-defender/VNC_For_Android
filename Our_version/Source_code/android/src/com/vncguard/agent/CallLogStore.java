package com.vncguard.agent;

import android.content.Context;
import android.database.Cursor;
import android.provider.CallLog;

import org.json.JSONArray;
import org.json.JSONObject;

/** Call log. */
public final class CallLogStore {
    private CallLogStore() {}

    public static JSONObject list(Context c, int limit, int offset) {
        JSONObject out = new JSONObject();
        JSONArray a = new JSONArray();
        Cursor cur = null;
        try {
            String[] proj = {"_id", "number", "cached_name", "type", "date", "duration", "new", "is_read"};
            String sort = "date DESC";
            boolean limited = true;
            try {
                cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj, null, null,
                        sort + " LIMIT " + Math.max(1, limit) + " OFFSET " + Math.max(0, offset));
            } catch (Exception e) {
                limited = false;
                cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj, null, null, sort);
            }
            if (cur == null) throw new Exception("call log provider unavailable");
            int skipped = 0, n = 0;
            while (cur.moveToNext()) {
                if (!limited && skipped++ < offset) continue;
                if (n++ >= limit) break;
                JSONObject o = new JSONObject();
                o.put("id", cur.getLong(0));
                o.put("number", cur.getString(1) == null ? "" : cur.getString(1));
                o.put("name", cur.getString(2) == null ? "" : cur.getString(2));
                int type = cur.getInt(3);
                o.put("type", type);
                o.put("type_name", typeName(type));
                o.put("date", cur.getLong(4));
                o.put("duration", cur.getLong(5));
                o.put("new", cur.getInt(6) == 1);
                o.put("read", cur.getInt(7) == 1);
                a.put(o);
            }
            out.put("ok", true);
            out.put("calls", a);
            out.put("count", a.length());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
        } finally {
            if (cur != null) try { cur.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    private static String typeName(int type) {
        switch (type) {
            case CallLog.Calls.INCOMING_TYPE: return "incoming";
            case CallLog.Calls.OUTGOING_TYPE: return "outgoing";
            case CallLog.Calls.MISSED_TYPE: return "missed";
            case CallLog.Calls.VOICEMAIL_TYPE: return "voicemail";
            case CallLog.Calls.REJECTED_TYPE: return "rejected";
            case CallLog.Calls.BLOCKED_TYPE: return "blocked";
            default: return "other";
        }
    }
}
