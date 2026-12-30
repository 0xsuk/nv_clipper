package com.nvclipper.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** The phone was restarted, or the app updated, while the services were off for PayPay. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        PauseService.backOn(context);
    }
}
