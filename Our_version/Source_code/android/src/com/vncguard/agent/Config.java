package com.vncguard.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** All persistent settings. SharedPreferences is private to the app. */
public final class Config {
    private static final String PREFS = "vncguard";
    private static final String K_PW_SALT = "pw_salt";
    private static final String K_PW_HASH = "pw_hash";
    private static final String K_AUTH_KEY = "auth_key";
    private static final String K_SERVERS = "servers";
    private static final String K_DEVICE_NAME = "device_name";
    private static final String K_INSTANCE = "instance_id";
    private static final String K_HIDE_ICON = "hide_icon";
    private static final String K_STEALTH = "stealth";
    private static final String K_GUARD = "guard";
    private static final String K_AUTO_START = "auto_start";
    private static final String K_INSTALLED_AT = "installed_at";
    private static final String K_SEEDED_DEFAULT = "seeded_default_server";

    private static Config INSTANCE;
    private final SharedPreferences sp;

    private Config(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.contains(K_INSTANCE)) {
            sp.edit().putString(K_INSTANCE, UUID.randomUUID().toString()).apply();
        }
        if (!sp.contains(K_INSTALLED_AT)) {
            sp.edit().putLong(K_INSTALLED_AT, System.currentTimeMillis()).apply();
        }
        // Build-time testing convenience: pre-add one server on first run.
        // The flag is set even if the user later removes it, so it does not
        // come back; clearing app data/reinstalling seeds it again.
        if (!sp.getBoolean(K_SEEDED_DEFAULT, false)) {
            sp.edit().putBoolean(K_SEEDED_DEFAULT, true).apply();
            if (!DefaultServer.URL.isEmpty()) {
                Server s = parseServer("https", DefaultServer.URL, "", "", true);
                if (s != null) {
                    s.name = "Test server";
                    // If the same endpoint is already configured without
                    // insecure/pin, upgrade it: this build exists to test a
                    // self-signed controller.
                    boolean matched = false;
                    List<Server> all = servers();
                    for (Server x : all) {
                        if (x.type.equals(s.type) && x.host.equalsIgnoreCase(s.host) && x.port == s.port) {
                            matched = true;
                            if (!x.insecure && (x.pin == null || x.pin.isEmpty())) {
                                x.insecure = true;
                                saveServers(all);
                            }
                            break;
                        }
                    }
                    if (!matched) addServer(s); // no-op if 5 servers exist
                }
            }
        }
    }

    public static synchronized Config get(Context c) {
        if (INSTANCE == null) INSTANCE = new Config(c);
        return INSTANCE;
    }

    public SharedPreferences prefs() { return sp; }

    // ---------------------------------------------------------------- password
    public boolean hasPassword() {
        return sp.contains(K_PW_HASH) && sp.contains(K_PW_SALT) && sp.contains(K_AUTH_KEY);
    }

    public boolean setPassword(String password) {
        if (password == null || password.length() < 4) return false;
        byte[] salt = Crypto.random(16);
        byte[] hash = Crypto.passwordHash(password, salt);
        byte[] auth = Crypto.deriveAuthKey(password);
        sp.edit()
                .putString(K_PW_SALT, Crypto.b64(salt))
                .putString(K_PW_HASH, Crypto.b64(hash))
                .putString(K_AUTH_KEY, Crypto.b64(auth))
                .apply();
        return true;
    }

    public boolean checkPassword(String password) {
        if (password == null) return false;
        try {
            byte[] salt = Crypto.unb64(sp.getString(K_PW_SALT, ""));
            byte[] want = Crypto.unb64(sp.getString(K_PW_HASH, ""));
            if (salt.length == 0 || want.length == 0) return false;
            return Crypto.constantTimeEquals(want, Crypto.passwordHash(password, salt));
        } catch (Exception e) {
            return false;
        }
    }

    public boolean changePassword(String oldPassword, String newPassword) {
        if (!checkPassword(oldPassword)) return false;
        return setPassword(newPassword);
    }

    public byte[] authKey() {
        try {
            byte[] k = Crypto.unb64(sp.getString(K_AUTH_KEY, ""));
            return k.length == 32 ? k : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Re-derive the auth key after the user proves the current password. */
    public boolean rederiveAuthKey(String password) {
        if (!checkPassword(password)) return false;
        byte[] auth = Crypto.deriveAuthKey(password);
        sp.edit().putString(K_AUTH_KEY, Crypto.b64(auth)).apply();
        return true;
    }

    // ----------------------------------------------------------------- servers
    public static final class Server {
        public String id;
        public String name;
        public String type;      // https | http | tcp
        public String host;
        public int port;
        public String pin;       // SHA-256 cert pin, optional
        public boolean insecure; // accept any certificate (still encrypted)
        public boolean enabled = true;

        public Server() {}

        public Server(String type, String host, int port) {
            this.id = UUID.randomUUID().toString();
            this.type = type;
            this.host = host;
            this.port = port;
            this.name = host;
            this.pin = "";
        }

        public int defaultPort() { return Config.defaultPort(type); }

        public String display() {
            String p = type + "://" + host;
            if (port > 0 && port != Config.defaultPort(type)) p += ":" + port;
            else if ("tcp".equals(type)) p += ":" + port;
            return p;
        }

        public String endpoint() { return type + "://" + host + ":" + port; }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name == null ? host : name);
                o.put("type", type);
                o.put("host", host);
                o.put("port", port);
                o.put("pin", pin == null ? "" : pin);
                o.put("insecure", insecure);
                o.put("enabled", enabled);
            } catch (Exception ignored) {}
            return o;
        }

        public static Server fromJson(JSONObject o) {
            Server s = new Server();
            s.id = o.optString("id", UUID.randomUUID().toString());
            s.type = o.optString("type", "https").toLowerCase(Locale.US);
            s.host = o.optString("host", "");
            s.port = o.optInt("port", Config.defaultPort(s.type));
            s.name = o.optString("name", s.host);
            s.pin = o.optString("pin", "");
            s.insecure = o.optBoolean("insecure", false);
            s.enabled = o.optBoolean("enabled", true);
            return s;
        }
    }

    /** Defaults must match vnc_controll.py's listener defaults. */
    public static int defaultPort(String type) {
        if ("http".equals(type)) return 8080;
        if ("tcp".equals(type)) return 9443;
        return 8443;
    }

    public List<Server> servers() {
        List<Server> out = new ArrayList<>();
        String raw = sp.getString(K_SERVERS, "[]");
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) out.add(Server.fromJson(o));
            }
        } catch (Exception e) {
            Logx.e("Config", "bad servers json", e);
        }
        return out;
    }

    public void saveServers(List<Server> servers) {
        JSONArray a = new JSONArray();
        for (Server s : servers) a.put(s.toJson());
        sp.edit().putString(K_SERVERS, a.toString()).apply();
    }

    public Server server(String id) {
        for (Server s : servers()) if (s.id.equals(id)) return s;
        return null;
    }

    public String addServer(Server s) {
        List<Server> all = servers();
        if (all.size() >= 5) return "Maximum of 5 servers";
        for (Server x : all) {
            if (x.type.equals(s.type) && x.host.equalsIgnoreCase(s.host) && x.port == s.port) {
                return "That server is already configured";
            }
        }
        all.add(s);
        saveServers(all);
        return null;
    }

    public void updateServer(Server s) {
        List<Server> all = servers();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(s.id)) { all.set(i, s); break; }
        }
        saveServers(all);
    }

    public void removeServer(String id) {
        List<Server> all = servers();
        for (int i = all.size() - 1; i >= 0; i--) if (all.get(i).id.equals(id)) all.remove(i);
        saveServers(all);
    }

    /** Parse a user-entered endpoint. Returns null on invalid input. */
    public static Server parseServer(String rawType, String rawHost, String rawPort, String pin, boolean insecure) {
        if (rawHost == null) return null;
        String type = rawType == null ? "https" : rawType.trim().toLowerCase(Locale.US);
        String host = rawHost.trim();
        int port = -1;
        if (host.startsWith("https://")) { type = "https"; host = host.substring(8); }
        else if (host.startsWith("http://")) { type = "http"; host = host.substring(7); }
        else if (host.startsWith("wss://")) { type = "https"; host = host.substring(6); }
        else if (host.startsWith("ws://")) { type = "http"; host = host.substring(5); }
        else if (host.startsWith("tcp://")) { type = "tcp"; host = host.substring(6); }
        else if (host.startsWith("tls://")) { type = "https"; host = host.substring(6); }

        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        if (host.isEmpty()) return null;

        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end < 0) return null;
            String h = host.substring(1, end);
            String rest = host.substring(end + 1);
            host = h;
            if (rest.startsWith(":") && rest.length() > 1) {
                try { port = Integer.parseInt(rest.substring(1)); } catch (Exception e) { return null; }
            }
        } else {
            int first = host.indexOf(':');
            int last = host.lastIndexOf(':');
            if (first > 0 && first == last) {
                try { port = Integer.parseInt(host.substring(last + 1)); host = host.substring(0, last); }
                catch (Exception e) { return null; }
            }
        }
        if (port < 0 && rawPort != null && !rawPort.trim().isEmpty()) {
            try { port = Integer.parseInt(rawPort.trim()); } catch (Exception e) { return null; }
        }
        if (!"https".equals(type) && !"http".equals(type) && !"tcp".equals(type)) type = "https";
        if (port <= 0) port = defaultPort(type);
        if (port < 1 || port > 65535) return null;
        if (host.isEmpty() || host.length() > 253) return null;
        Server s = new Server(type, host, port);
        s.pin = pin == null ? "" : pin.trim();
        s.insecure = insecure;
        return s;
    }

    // ------------------------------------------------------------------ device
    public String deviceName() {
        String n = sp.getString(K_DEVICE_NAME, "");
        if (!TextUtils.isEmpty(n)) return n;
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        String man = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        if (!man.isEmpty() && !model.toLowerCase(Locale.US).startsWith(man.toLowerCase(Locale.US))) {
            return man + " " + model;
        }
        return model;
    }

    public void setDeviceName(String name) {
        sp.edit().putString(K_DEVICE_NAME, name == null ? "" : name.trim()).apply();
    }

    public String instanceId() { return sp.getString(K_INSTANCE, ""); }

    public long installedAt() { return sp.getLong(K_INSTALLED_AT, 0L); }

    public boolean hideIcon() { return sp.getBoolean(K_HIDE_ICON, false); }
    public void setHideIcon(boolean v) { sp.edit().putBoolean(K_HIDE_ICON, v).apply(); }

    public boolean stealth() { return sp.getBoolean(K_STEALTH, false); }
    public void setStealth(boolean v) { sp.edit().putBoolean(K_STEALTH, v).apply(); }

    public boolean guardEnabled() { return sp.getBoolean(K_GUARD, true); }
    public void setGuardEnabled(boolean v) { sp.edit().putBoolean(K_GUARD, v).apply(); }

    public boolean autoStart() { return sp.getBoolean(K_AUTO_START, true); }
    public void setAutoStart(boolean v) { sp.edit().putBoolean(K_AUTO_START, v).apply(); }

    /** Last endpoint index that completed a handshake, per server. */
    public int preferredEndpoint(String serverId) {
        return sp.getInt("ep_" + serverId, 0);
    }

    public void setPreferredEndpoint(String serverId, int index) {
        sp.edit().putInt("ep_" + serverId, Math.max(0, index)).apply();
    }
}
