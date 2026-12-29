package com.nvclipper.android;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Records the owner saying the wake word, and other sounds that must not trigger it, to test and train the model.
 * Files stay in the app's own folder (files/wake) until they are copied off by hand.
 */
public class WakeRecorderActivity extends Activity {
    private static final int RATE = 16000;
    private static final int TAKES = 30;
    private static final float TAKE_SECONDS = 2.4f;
    private static final float PAUSE_SECONDS = 0.8f;
    private static final int OTHER_SECONDS = 120;
    private static final int QUIET_PEAK = 600;
    private static final String[] MANNERS = {"ふつうに", "すこし小さめに", "早口で"};

    private TextView prompt;
    private TextView status;
    private LinearLayout choices;
    private Button stop;
    private volatile boolean running;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        page.setPadding(pad, pad, pad, pad);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(pad, pad + insets.getSystemWindowInsetTop(), pad, pad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        prompt = new TextView(this);
        prompt.setTextSize(34);
        prompt.setGravity(Gravity.CENTER);
        status = new TextView(this);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        addChoice("「OK ナビ」 静かな場所", "wake_quiet", true);
        addChoice("「OK ナビ」 音楽を流しながら", "wake_music", true);
        addChoice("「OK ナビ」 停車中の車の中", "wake_car", true);
        addChoice("合言葉を言わない（音楽、会話、走行音）", "other", false);
        stop = new Button(this);
        stop.setText("やめる");
        stop.setVisibility(View.GONE);
        stop.setOnClickListener(v -> running = false);

        page.addView(prompt, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        page.addView(status);
        page.addView(choices);
        page.addView(stop);
        setContentView(page);
        showIdle("場所を選ぶと始まります");
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override
    protected void onStop() {
        running = false;
        super.onStop();
    }

    private void addChoice(String text, String name, boolean wake) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(v -> start(name, wake));
        choices.addView(button);
    }

    private void showIdle(String text) {
        prompt.setText(text);
        prompt.setBackgroundColor(Color.TRANSPARENT);
        prompt.setTextColor(Color.GRAY);
        choices.setVisibility(View.VISIBLE);
        stop.setVisibility(View.GONE);
        int wake = 0;
        int other = 0;
        File[] sessions = root().listFiles();
        for (File session : sessions == null ? new File[0] : sessions) {
            String[] files = session.list();
            int count = files == null ? 0 : files.length;
            if (session.getName().startsWith("wake_")) {
                wake += count;
            } else {
                other += count;
            }
        }
        status.setText("録音済み: 合言葉 " + wake + " 回、それ以外 " + other + " 本");
    }

    private void show(String text, int color) {
        runOnUiThread(() -> {
            prompt.setText(text);
            prompt.setTextColor(Color.WHITE);
            prompt.setBackgroundColor(color);
        });
    }

    private File root() {
        return new File(getExternalFilesDir(null), "wake");
    }

    private void start(String name, boolean wake) {
        if (running || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        running = true;
        choices.setVisibility(View.GONE);
        stop.setVisibility(View.VISIBLE);
        File folder = new File(root(), name + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()));
        new Thread(() -> record(folder, wake), "wake-recorder").start();
    }

    private void record(File folder, boolean wake) {
        String result = "終わり。ありがとう";
        AudioRecord recorder = null;
        try {
            int buffer = Math.max(RATE, AudioRecord.getMinBufferSize(
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer * 2);
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED || !folder.mkdirs()) {
                throw new IOException("recorder or folder not ready");
            }
            recorder.startRecording();
            show("準備…", Color.DKGRAY);
            read(recorder, 1.5f);
            if (wake) {
                recordTakes(recorder, folder);
            } else {
                show("合言葉は言わずに\nそのまま", Color.rgb(30, 80, 140));
                for (int i = 1; running && i <= OTHER_SECONDS / 30; i++) {
                    int part = i;
                    runOnUiThread(() -> status.setText(part + " / " + OTHER_SECONDS / 30));
                    short[] sound = read(recorder, 30);
                    if (running) {
                        save(new File(folder, String.format(Locale.US, "%02d.wav", i)), sound);
                    }
                }
            }
            if (!running) {
                result = "途中まで保存しました";
            }
        } catch (IOException | RuntimeException exc) {
            Log.w("NvWake", "recording failed", exc);
            result = "録音できませんでした";
        } finally {
            if (recorder != null) {
                recorder.release();
            }
            running = false;
        }
        String text = result;
        runOnUiThread(() -> showIdle(text));
    }

    private void recordTakes(AudioRecord recorder, File folder) throws IOException {
        int quietInARow = 0;
        for (int i = 0; running && i < TAKES; i++) {
            String manner = MANNERS[i * MANNERS.length / TAKES];
            int take = i + 1;
            runOnUiThread(() -> status.setText(take + " / " + TAKES + "　" + manner));
            show("「OK ナビ」\n" + manner, Color.rgb(20, 120, 60));
            short[] sound = read(recorder, TAKE_SECONDS);
            if (!running) {
                return;
            }
            save(new File(folder, String.format(Locale.US, "%02d.wav", take)), sound);
            int peak = 0;
            for (short sample : sound) {
                peak = Math.max(peak, Math.abs(sample));
            }
            quietInARow = peak < QUIET_PEAK ? quietInARow + 1 : 0;
            show(quietInARow >= 2 ? "声が入っていないかも" : "…", Color.DKGRAY);
            read(recorder, PAUSE_SECONDS);
        }
    }

    private short[] read(AudioRecord recorder, float seconds) throws IOException {
        short[] sound = new short[Math.round(seconds * RATE)];
        int filled = 0;
        while (running && filled < sound.length) {
            int count = recorder.read(sound, filled, Math.min(RATE / 10, sound.length - filled));
            if (count <= 0) {
                throw new IOException("read returned " + count);
            }
            filled += count;
        }
        return sound;
    }

    private static void save(File file, short[] sound) throws IOException {
        int bytes = sound.length * 2;
        ByteBuffer out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes("US-ASCII")).putInt(36 + bytes).put("WAVEfmt ".getBytes("US-ASCII"));
        out.putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2);
        out.putShort((short) 2).putShort((short) 16).put("data".getBytes("US-ASCII")).putInt(bytes);
        for (short sample : sound) {
            out.putShort(sample);
        }
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(out.array());
        }
    }
}
