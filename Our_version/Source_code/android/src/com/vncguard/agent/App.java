package com.vncguard.agent;

import android.app.Application;

/** Application entry point. */
public final class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Config cfg = Config.get(this);
        Stealth.ensureChannels(this);
        // Re-apply after an update/reboot in case the package manager reset it.
        Stealth.applyIconState(this);
        if (cfg.autoStart() && cfg.hasPassword() && !cfg.servers().isEmpty()) {
            BootReceiver.startAgent(this);
        }
    }
}
