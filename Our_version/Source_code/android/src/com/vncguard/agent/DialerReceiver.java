package com.vncguard.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Secret dialer code *#*#8422#*#* opens the parent settings when the icon is hidden. */
public final class DialerReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null || !"android.provider.Telephony.SECRET_CODE".equals(intent.getAction())) return;
            Intent i = new Intent(context, SetupActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra("from_dialer", true);
            context.startActivity(i);
            Logx.d("Dialer", "secret code opened setup");
        } catch (Exception e) {
            Logx.w("Dialer", "open: " + e.getMessage());
        }
    }
}
