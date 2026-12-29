package com.nvclipper.android;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;

/** One soft, low sound for "speak now", so that nobody has to look at the screen. */
final class Chime {
    private Chime() {
    }

    static void listening(Context context) {
        MediaPlayer player = MediaPlayer.create(context.getApplicationContext(), R.raw.listening,
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                AudioManager.AUDIO_SESSION_ID_GENERATE);
        if (player != null) {
            player.setOnCompletionListener(MediaPlayer::release);
            player.start();
        }
    }
}
