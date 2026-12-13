package com.vncguard.agent;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.widget.Toast;

import org.json.JSONObject;

/** Asks for MediaProjection consent, then hands the token to the service. */
public final class ConsentActivity extends Activity {
    private static final int REQ = 701;
    private PowerManager.WakeLock wakeLock;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The consent sheet draws only while the display is on; a request
        // that arrives while the phone lies locked/screen-off otherwise
        // launches an invisible, paused dialog nobody can confirm.
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP
                        | PowerManager.ON_AFTER_RELEASE, "vncguard:consent");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(30000);
            }
        } catch (Exception ignored) {}
        // Best effort: dismiss an *insecure* keyguard so the sheet is
        // fully visible. A secure PIN/pattern still shows its bouncer;
        // the sheet can draw over it where the accessibility service's
        // node clicks can still reach the button.
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                if (km != null && km.isKeyguardLocked()) {
                    km.requestDismissKeyguard(this, null);
                }
            }
        } catch (Exception ignored) {}
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                finish();
                return;
            }
            // Android 14+ requires a fresh confirmation for every capture
            // session. The accessibility service clicks it for the owner,
            // so the dialog flashes but nobody has to touch the phone.
            ScreenPermission.expectConsent(60000);
            GuardAccessibilityService.scanForConsent();
            // Android 14+ otherwise opens the "select an app" picker first.
            // Asking for the default display directly keeps the classic
            // confirm dialog, which is one button.
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startActivityForResult(mpm.createScreenCaptureIntent(
                        android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()), REQ);
            } else {
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ);
            }
        } catch (Exception e) {
            Toast.makeText(this, "Screen capture is unavailable: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override protected void onDestroy() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        wakeLock = null;
        super.onDestroy();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ) { finish(); return; }
        ScreenPermission.consentDone();
        // The fallback alert (posted only if the sheet was still waiting
        // after 4 s) is stale once the result is in.
        Stealth.cancelAlert(this);
        try {
            if (resultCode == RESULT_OK && data != null) {
                ScreenPermission.set(resultCode, data);
                BootReceiver.startAgent(this);
                try {
                    startService(new Intent(this, AgentService.class).setAction(AgentService.ACTION_SCREEN_READY));
                } catch (Exception ignored) {}
                AgentService.broadcastEvent("screen_ready", new JSONObject().put("ok", true));
                Toast.makeText(this, "Screen capture is ready", Toast.LENGTH_SHORT).show();
            } else {
                AgentService.broadcastEvent("screen_denied", new JSONObject().put("ok", false));
                Toast.makeText(this, "Screen capture was not granted", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Logx.w("Consent", "result: " + e.getMessage());
        }
        finish();
    }
}
