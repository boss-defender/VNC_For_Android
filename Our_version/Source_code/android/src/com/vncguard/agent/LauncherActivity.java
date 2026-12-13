package com.vncguard.agent;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Invisible launcher entry; the real UI is SetupActivity. */
public final class LauncherActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Intent i = new Intent(this, SetupActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Exception e) {
            Logx.w("Launcher", "open: " + e.getMessage());
        }
        finish();
    }
}
