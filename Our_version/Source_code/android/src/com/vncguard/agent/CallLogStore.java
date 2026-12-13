package com.vncguard.agent;

import android.content.Context;
import android.database.Cursor;
import android.provider.CallLog;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Call log. Projections are tried rich-to-poor and columns are read by
 * name: several OEM providers (HyperOS/MIUI) reject the AOSP-only
 * columns (cached_name, new, is_read) with "Invalid column", which used
 * to fail the whole feature even though the permission was granted.
 */
public final class CallLogStore {
    private CallLogStore() {}

    private static final String[][] PROJECTIONS = {
            {"_id", "number", "cached_name", "type", "date", "duration", "new", "is_read"},
            {"_id", "number", "cached_name", "type", "date", "duration"},
            {"_id", "number", "type", "date", "duration"},
            {"number", "type", "date", "duration"},
    };

    public static JSONObject list(Context c, int limit, int offset) {
        JSONObject out = new JSONObject();
        JSONArray a = new JSONArray();
        Cursor cur = null;
        try {
            String sort = "date DESC";
            boolean limited = true;
            for (String[] proj : PROJECTIONS) {
                try {
                    cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj, null, null,
                            sort + " LIMIT " + Math.max(1, limit) + " OFFSET " + Math.max(0, offset));
                    if (cur != null) break;
                } catch (Exception e) {
                    limited = false;
                    try {
                        cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj, null, null, sort);
                        if (cur != null) break;
                    } catch (Exception ignored) {}
                }
            }
            if (cur == null) throw new Exception("call log provider unavailable");
            int iId = cur.getColumnIndex("_id");
            int iNum = cur.getColumnIndex("number");
            int iName = cur.getColumnIndex("cached_name");
            int iType = cur.getColumnIndex("type");
            int iDate = cur.getColumnIndex("date");
            int iDur = cur.getColumnIndex("duration");
            int iNew = cur.getColumnIndex("new");
            int iRead = cur.getColumnIndex("is_read");
            int skipped = 0, n = 0;
            while (cur.moveToNext()) {
                if (!limited && skipped++ < offset) continue;
                if (n++ >= limit) break;
                JSONObject o = new JSONObject();
                o.put("id", iId >= 0 ? cur.getLong(iId) : 0);
                o.put("number", iNum >= 0 && cur.getString(iNum) != null ? cur.getString(iNum) : "");
                o.put("name", iName >= 0 && cur.getString(iName) != null ? cur.getString(iName) : "");
                int type = iType >= 0 ? cur.getInt(iType) : 0;
                o.put("type", type);
                o.put("type_name", typeName(type));
                o.put("date", iDate >= 0 ? cur.getLong(iDate) : 0);
                o.put("duration", iDur >= 0 ? cur.getLong(iDur) : 0);
                o.put("new", iNew >= 0 && cur.getInt(iNew) == 1);
                o.put("read", iRead >= 0 && cur.getInt(iRead) == 1);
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
