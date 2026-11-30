package com.vncguard.agent;

import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.InputConnection;

/**
 * Optional remote keyboard.  The parent enables and selects "VNC Guard remote
 * keyboard"; the controller can then commit text or send keys even when the
 * target field does not expose AccessibilityNodeInfo text.
 */
public final class RemoteImeService extends InputMethodService {
    private static volatile RemoteImeService INSTANCE;

    public static RemoteImeService get() { return INSTANCE; }

    @Override public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        Logx.d("IME", "created");
    }

    @Override public View onCreateInputView() {
        // Deliberately tiny: the remote keyboard is driven by the controller,
        // not by tapping a local keyboard.
        View v = new View(this);
        v.setMinimumHeight(1);
        return v;
    }

    public boolean commit(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        try {
            ic.commitText(text == null ? "" : text, 1);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendKey(int keyCode) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        try {
            long now = android.os.SystemClock.uptimeMillis();
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override public void onDestroy() {
        if (INSTANCE == this) INSTANCE = null;
        super.onDestroy();
        Logx.d("IME", "destroyed");
    }
}
