package com.nvclipper.android;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;

/**
 * The user is always heard with the phone's own microphone. Android would switch to the input of
 * any USB sound adapter, even with nothing plugged into it.
 */
final class Mic {
    private Mic() {
    }

    /** Null leaves the choice to Android. */
    static AudioDeviceInfo device(Context context) {
        for (AudioDeviceInfo device : context.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                return device;
            }
        }
        return null;
    }
}
