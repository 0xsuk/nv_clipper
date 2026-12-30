package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.audiofx.DynamicsProcessing;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A volume for each app. Android has no such setting, but a gain can be attached to an app's audio
 * session. The session numbers are only visible in "dumpsys audio", which needs the DUMP
 * permission, granted once from a PC:
 *   adb shell pm grant com.nvclipper.android android.permission.DUMP
 */
final class AppVolume {
    private static final String TAG = "AppVolume";
    /** NV Clipper's own two sounds; every other key is a package name */
    static final String VOICE = "voice";
    static final String ENGINE = "engine";
    private static final String OTHER = "uid:";
    private static final String BOOT = "boot count";
    private static final String MAPS = "com.google.android.apps.maps";
    /** Percent; a turn must not be missed because of a conversation */
    private static final int MAPS_WHILE_TALKING = 40;

    private static final Pattern PLAYER = Pattern.compile(
            "AudioPlaybackConfiguration piid:.* u/pid:(\\d+)/\\d+ state:(\\w+) .*sessionId:(\\d+)");
    private static final Map<Integer, Gain> gains = new HashMap<>();      // by session, only on the worker
    private static Handler worker;
    private static Context app;
    private static boolean muted;                                          // only on the worker

    private static final class Gain {
        final String packageName;
        final DynamicsProcessing effect;

        Gain(String packageName, DynamicsProcessing effect) {
            this.packageName = packageName;
            this.effect = effect;
        }
    }

    private AppVolume() {
    }

    static boolean isPermitted(Context context) {
        return context.checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED;
    }

    /** Follows what is playing for as long as the process lives. */
    static void start(Context context) {
        if (worker != null || !isPermitted(context)) {
            return;
        }
        app = context.getApplicationContext();
        forgetAfterReboot();
        HandlerThread thread = new HandlerThread("app-volume");
        thread.start();
        worker = new Handler(thread.getLooper());
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        audio.registerAudioPlaybackCallback(new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                scanSoon(0);
            }
        }, worker);
        scanSoon(0);
    }

    /** Other apps are at 100 again after the phone restarts; the assistant's own voice keeps its volume. */
    private static void forgetAfterReboot() {
        int boot = Settings.Global.getInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 0);
        if (prefs(app).getInt(BOOT, -1) != boot) {
            int voice = get(app, VOICE);
            prefs(app).edit().clear().putInt(VOICE, voice).putInt(BOOT, boot).apply();
        }
    }

    /** 0 to 100 */
    static int get(Context context, String key) {
        if (key.equals(ENGINE)) {
            return (int) Math.round(EngineSound.volume(context) * 100);
        }
        return prefs(context).getInt(key, 100);
    }

    static void set(Context context, String key, int value) {
        int percent = Math.max(0, Math.min(100, value));
        if (key.equals(ENGINE)) {
            EngineSound.setVolume(context, percent / 100.0);
            return;
        }
        prefs(context).edit().putInt(key, percent).apply();
        if (worker != null && !key.equals(VOICE)) {
            worker.post(() -> {
                boolean known = false;
                for (Gain gain : gains.values()) {
                    if (gain.packageName.equals(key)) {
                        gain.effect.setInputGainAllChannelsTo(wantedGain(key));
                        known = true;
                    }
                }
                if (!known) {
                    scanSoon(200);
                }
            });
        }
    }

    /** Silences every other app, and lowers the guidance of Maps, from the call to the assistant until its answer has been read out. */
    static void setMuted(boolean value) {
        if (worker == null) {
            return;
        }
        worker.post(() -> {
            if (muted == value) {
                return;
            }
            muted = value;
            for (Gain gain : gains.values()) {
                gain.effect.setInputGainAllChannelsTo(wantedGain(gain.packageName));
            }
            worker.removeCallbacks(SCAN);
            scan();
        });
    }

    private static float wantedGain(String packageName) {
        int own = get(app, packageName);
        return decibels(!muted ? own : packageName.equals(MAPS) ? Math.min(own, MAPS_WHILE_TALKING) : 0);
    }

    /** Loudness is heard on a curve: squared, half the slider sounds about half as loud. */
    private static float decibels(int percent) {
        return percent == 0 ? -96f : (float) (40 * Math.log10(percent / 100.0));
    }

    private static final Runnable SCAN = AppVolume::scan;

    private static void scanSoon(long delayMs) {
        worker.removeCallbacks(SCAN);
        worker.postDelayed(SCAN, delayMs);
    }

    private static void scan() {
        Map<Integer, String> wanted = new HashMap<>();      // uid to package
        for (String name : MonitorApps.allowed(app)) {
            try {
                if (get(app, name) < 100 || muted && name.equals(MAPS)) {
                    wanted.put(app.getPackageManager().getPackageUid(name, 0), name);
                }
            } catch (PackageManager.NameNotFoundException exc) {
                // not installed
            }
        }
        if (wanted.isEmpty() && gains.isEmpty() && !muted) {
            return;
        }
        int speechUid = muted ? speechUid() : -1;
        Set<Integer> present = new HashSet<>();
        try {
            Process process = new ProcessBuilder("dumpsys", "audio").redirectErrorStream(true).start();
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    Matcher player = PLAYER.matcher(line);
                    if (!player.find() || player.group(2).equals("released") || player.group(3).equals("0")) {
                        continue;
                    }
                    int session = Integer.parseInt(player.group(3));
                    present.add(session);
                    int uid = Integer.parseInt(player.group(1));
                    String name = wanted.get(uid);
                    if (name == null && muted && uid != android.os.Process.myUid() && uid != speechUid
                            && player.group(2).equals("started")) {
                        name = OTHER + uid;
                    }
                    if (name != null && !gains.containsKey(session)) {
                        attach(session, name);
                    }
                }
            }
        } catch (IOException exc) {
            Log.w(TAG, "could not list the players", exc);
            return;
        }
        for (Iterator<Map.Entry<Integer, Gain>> all = gains.entrySet().iterator(); all.hasNext(); ) {
            Map.Entry<Integer, Gain> entry = all.next();
            boolean onlyMuted = !muted && !wanted.containsValue(entry.getValue().packageName);
            if (onlyMuted || !present.contains(entry.getKey())) {
                entry.getValue().effect.release();
                all.remove();
            }
        }
    }

    /** The assistant's own voice is played by the phone's speech app. */
    private static int speechUid() {
        String engine = Settings.Secure.getString(app.getContentResolver(), Settings.Secure.TTS_DEFAULT_SYNTH);
        try {
            return app.getPackageManager().getPackageUid(engine == null ? "com.google.android.tts" : engine, 0);
        } catch (PackageManager.NameNotFoundException exc) {
            return -1;
        }
    }

    private static void attach(int session, String name) {
        try {
            // Every processing stage is off; only the input gain is used, so the sound is not coloured
            DynamicsProcessing.Config config = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, 2, false, 0, false, 0, false, 0, false)
                    .setInputGainAllChannelsTo(wantedGain(name)).build();
            DynamicsProcessing effect = new DynamicsProcessing(0, session, config);
            effect.setEnabled(true);
            gains.put(session, new Gain(name, effect));
            Log.i(TAG, name + " session " + session + " at " + (muted ? Math.round(wantedGain(name)) + " dB for the assistant" : get(app, name) + "%"));
        } catch (RuntimeException exc) {
            Log.w(TAG, "no gain for " + name, exc);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("app_volume", Context.MODE_PRIVATE);
    }
}
