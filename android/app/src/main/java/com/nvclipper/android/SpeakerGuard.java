package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

/** Keeps a newly connected sound adapter (USB or headphone socket) from taking over the sound, and from being loud. */
final class SpeakerGuard extends AudioDeviceCallback {
    private static final String TAG = "SpeakerGuard";
    private static final int HIGHEST_PERCENT = 30;
    private static final int GAP_MS = 1000;

    private final Context context;
    private final AudioManager audio;
    private final SharedPreferences prefs;
    private final Handler handler;
    private final Runnable check = this::lowerWhenInUse;
    private int waitingFor = -1;

    SpeakerGuard(Context context, Handler handler) {
        this.context = context;
        Output.prepare(context);
        this.handler = handler;
        audio = context.getSystemService(AudioManager.class);
        prefs = context.getSharedPreferences("speaker", Context.MODE_PRIVATE);
        audio.registerAudioDeviceCallback(this, handler);
    }

    void close() {
        audio.unregisterAudioDeviceCallback(this);
        handler.removeCallbacks(check);
    }

    /** Also called once with everything that is connected already; the id tells a new connection from a restart. */
    @Override
    public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
        for (AudioDeviceInfo device : added) {
            if (!device.isSink() || !isPlug(device.getType())) {
                continue;
            }
            if (prefs.getInt("last", -1) != device.getId()) {
                prefs.edit().putInt("last", device.getId()).apply();
                Output.leaveAdapter(context);
            }
            if (prefs.getInt("lowered", -1) != device.getId()) {
                waitingFor = device.getId();
                handler.removeCallbacks(check);
                handler.post(check);
            }
        }
    }

    @Override
    public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
        for (AudioDeviceInfo device : removed) {
            if (device.getId() == waitingFor) {
                handler.removeCallbacks(check);
            }
        }
    }

    /**
     * Android keeps a volume for each output and only the one in use can be set. With Bluetooth
     * connected too, that can be much later than the plugging in.
     */
    private void lowerWhenInUse() {
        if (!isInUse()) {
            handler.postDelayed(check, GAP_MS);
            return;
        }
        prefs.edit().putInt("lowered", waitingFor).apply();
        int limit = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * HIGHEST_PERCENT / 100;
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        Log.i(TAG, "speaker connected, volume " + now + ", limit " + limit);
        if (now > limit) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, limit, AudioManager.FLAG_SHOW_UI);
        }
    }

    private boolean isInUse() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        for (AudioDeviceInfo device : audio.getAudioDevicesForAttributes(
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())) {
            if (isPlug(device.getType())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPlug(int type) {
        return type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_LINE_ANALOG;
    }
}
