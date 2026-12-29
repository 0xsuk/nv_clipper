package com.nvclipper.android;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

/** Sends play, pause and skip keys to whichever player was used last. Works after the calling activity is gone. */
final class MediaKeys {
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final int GAP_MS = 400;

    private MediaKeys() {
    }

    static void send(Context context, int keyCode, int times, long delayMs) {
        AudioManager audio = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
        for (int i = 0; i < times; i++) {
            HANDLER.postDelayed(() -> {
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            }, delayMs + (long) i * GAP_MS);
        }
    }
}
