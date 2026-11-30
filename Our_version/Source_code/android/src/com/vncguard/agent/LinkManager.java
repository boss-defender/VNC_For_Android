package com.vncguard.agent;

import android.content.Context;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Owns one Link per enabled server (maximum 5). */
public final class LinkManager {
    private static LinkManager INSTANCE;
    private final Context app;
    private final Link.Listener listener;
    private final Map<String, Link> links = new LinkedHashMap<>();
    private boolean started = false;

    private LinkManager(Context c, Link.Listener listener) {
        this.app = c.getApplicationContext();
        this.listener = listener;
    }

    public static synchronized LinkManager init(Context c, Link.Listener listener) {
        // A recreated AgentService must not keep links whose listener points at
        // the destroyed service instance.
        if (INSTANCE != null) INSTANCE.stopAll();
        INSTANCE = new LinkManager(c, listener);
        return INSTANCE;
    }

    public static synchronized LinkManager get() { return INSTANCE; }

    public synchronized void startAll() {
        if (started) return;
        started = true;
        for (Config.Server s : Config.get(app).servers()) {
            if (!s.enabled) continue;
            Link l = new Link(app, s, listener);
            links.put(s.id, l);
            l.start();
        }
        Logx.d("Links", "started " + links.size() + " link(s)");
    }

    public synchronized void stopAll() {
        started = false;
        for (Link l : links.values()) l.stop();
        links.clear();
        Logx.d("Links", "stopped");
    }

    public synchronized void reload() {
        stopAll();
        startAll();
    }

    public synchronized void restart(String id) {
        Link old = links.remove(id);
        if (old != null) old.stop();
        Config.Server s = Config.get(app).server(id);
        if (s != null && s.enabled && started) {
            Link l = new Link(app, s, listener);
            links.put(s.id, l);
            l.start();
        }
    }

    public synchronized void addAndStart(Config.Server s) {
        if (!s.enabled) return;
        if (!started) {
            // The service was started before any server existed; start the
            // whole set now so the first configured server connects.
            startAll();
            return;
        }
        Link old = links.remove(s.id);
        if (old != null) old.stop();
        Link l = new Link(app, s, listener);
        links.put(s.id, l);
        l.start();
    }

    public synchronized void remove(String id) {
        Link l = links.remove(id);
        if (l != null) l.stop();
    }

    public synchronized Link link(String id) { return links.get(id); }

    public synchronized List<Link> snapshot() { return new ArrayList<>(links.values()); }

    public synchronized int readyCount() {
        int n = 0;
        for (Link l : links.values()) if (l.isReady()) n++;
        return n;
    }

    public synchronized JSONArray status() {
        JSONArray a = new JSONArray();
        for (Link l : links.values()) a.put(l.statusJson());
        return a;
    }
}
