package com.vncguard.agent;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/** Device admin receiver.  The password gate lives in the accessibility guard. */
public final class AdminReceiver extends DeviceAdminReceiver {
    @Override public void onEnabled(Context context, Intent intent) {
        Logx.d("Admin", "enabled");
    }

    @Override public void onDisabled(Context context, Intent intent) {
        Logx.w("Admin", "disabled");
    }

    @Override public CharSequence onDisableRequested(Context context, Intent intent) {
        return "VNC Guard is protected. Enter the parent password in the app before disabling device admin.";
    }

    @Override public void onPasswordChanged(Context context, Intent intent) {
        Logx.d("Admin", "password changed");
    }
}
