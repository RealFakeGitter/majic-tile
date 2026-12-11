package com.buddyapps.majictile;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Puts the left-behind watch back on after a restart, when the user has trackers marked. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) return;
        GuardService.update(context);
        ButtonWatchService.update(context);
    }
}
