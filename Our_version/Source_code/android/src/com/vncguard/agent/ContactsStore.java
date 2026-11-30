package com.vncguard.agent;

import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract;

import org.json.JSONArray;
import org.json.JSONObject;

/** Contacts (name + phone numbers). */
public final class ContactsStore {
    private ContactsStore() {}

    public static JSONObject list(Context c, int limit, int offset, String query) {
        JSONObject out = new JSONObject();
        JSONArray a = new JSONArray();
        Cursor cur = null;
        try {
            String[] proj = {
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.LABEL,
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID
            };
            String sel = null;
            String[] args = null;
            if (query != null && !query.trim().isEmpty()) {
                sel = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ?";
                args = new String[]{"%" + query.trim() + "%", "%" + query.trim() + "%"};
            }
            String sort = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC";
            boolean limited = true;
            try {
                cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        proj, sel, args, sort + " LIMIT " + Math.max(1, limit) + " OFFSET " + Math.max(0, offset));
            } catch (Exception e) {
                limited = false;
                cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        proj, sel, args, sort);
            }
            if (cur == null) throw new Exception("contacts provider unavailable");
            int skipped = 0, n = 0;
            while (cur.moveToNext()) {
                if (!limited && skipped++ < offset) continue;
                if (n++ >= limit) break;
                JSONObject o = new JSONObject();
                o.put("name", cur.getString(0) == null ? "" : cur.getString(0));
                o.put("number", cur.getString(1) == null ? "" : cur.getString(1));
                int type = cur.getInt(2);
                o.put("type", type);
                o.put("label", cur.getString(3) == null ? typeLabel(type) : cur.getString(3));
                o.put("contact_id", cur.getLong(4));
                a.put(o);
            }
            out.put("ok", true);
            out.put("contacts", a);
            out.put("count", a.length());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
        } finally {
            if (cur != null) try { cur.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    private static String typeLabel(int type) {
        switch (type) {
            case ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE: return "mobile";
            case ContactsContract.CommonDataKinds.Phone.TYPE_HOME: return "home";
            case ContactsContract.CommonDataKinds.Phone.TYPE_WORK: return "work";
            case ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK: return "fax";
            case ContactsContract.CommonDataKinds.Phone.TYPE_MAIN: return "main";
            default: return "other";
        }
    }
}
