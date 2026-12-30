package com.nvclipper.android;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * Its own icon on the phone. PayPay refuses to work while services that can press buttons are on, so they are
 * really switched off before it opens; PauseService switches them on again afterwards.
 */
public class PayActivity extends Activity {
    static final String PAYPAY = "jp.ne.paypay.android.app";
    private static final int SETTLE_MS = 700;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent paypay = getPackageManager().getLaunchIntentForPackage(PAYPAY);
        if (paypay == null || !PauseService.isPermitted(this)) {
            Toast.makeText(this, paypay == null ? R.string.pay_missing : R.string.pay_not_permitted, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        PauseService.pause(this);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            startActivity(paypay);
            finish();
        }, SETTLE_MS);
    }
}
