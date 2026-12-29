package com.nvclipper.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Waits for「OK ナビ」. Everything is judged on the phone; nothing is kept or sent.
 * The model was trained with wakeword/ok_navi.ipynb and takes 80 ms of sound at a time.
 */
final class WakeListener {
    private static final String TAG = "NvWake";
    private static final int RATE = 16000;
    private static final int STEP = 1280;
    private static final int WARM_UP_STEPS = 25;
    /** The user's recordings score 0.83 and up; three hours of other Japanese speech reached 0.52 once */
    private static final float THRESHOLD = 0.6f;
    private static final String KEY_ON = "on";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Context app;
    /** Who wants to be called, by owner: the monitor service, or the app open on the phone */
    private static final Map<Object, Runnable> actions = new LinkedHashMap<>();
    private static Worker worker;
    private static boolean paused;
    private static boolean overSpeech;

    private WakeListener() {
    }

    static boolean isOn(Context context) {
        return context.getSharedPreferences("wake", Context.MODE_PRIVATE).getBoolean(KEY_ON, true);
    }

    static void setOn(Context context, boolean value) {
        context.getSharedPreferences("wake", Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, value).apply();
        update();
    }

    // All on the main thread

    /** Listens until every owner has stopped, except while paused. The first owner's onWake runs, on the main thread. */
    static void start(Context context, Object owner, Runnable onWake) {
        app = context.getApplicationContext();
        actions.put(owner, onWake);
        update();
    }

    static void stop(Object owner) {
        actions.remove(owner);
        update();
    }

    /** Frees the microphone while a request is being recorded. */
    static void pause() {
        paused = true;
        update();
    }

    static void resume() {
        paused = false;
        update();
    }

    /** For cutting an answer short: our own voice is removed from what the microphone hears. */
    static void listenOverSpeech() {
        overSpeech = true;
        resume();
        overSpeech = false;
    }

    private static void update() {
        boolean run = app != null && !actions.isEmpty() && !paused && isOn(app)
                && app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (run && worker == null) {
            worker = new Worker();
            worker.start();
        } else if (!run && worker != null) {
            worker.running = false;
            worker = null;
        }
    }

    private static void woken(Worker from) {
        if (worker == from && !actions.isEmpty()) {
            pause();
            actions.values().iterator().next().run();
            // VoiceActivity resumes us when it closes; this covers the case that it never opened
            MAIN.postDelayed(() -> {
                if (paused && !VoiceActivity.isOpen()) {
                    resume();
                }
            }, 5000);
        }
    }

    private static final class Worker extends Thread {
        volatile boolean running = true;
        private final boolean cancelEcho = overSpeech;

        Worker() {
            super("wake-listener");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            try (Model model = new Model(app)) {
                testFile(model);
                listen(model);
            } catch (OrtException | IOException | RuntimeException exc) {
                Log.w(TAG, "stopped", exc);
            }
        }

        @SuppressLint("MissingPermission")
        private void listen(Model model) throws OrtException {
            int bytes = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT), STEP * 2 * 8);
            AudioRecord record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes);
            AcousticEchoCanceler echo = null;
            try {
                record.setPreferredDevice(Mic.device(app));
                if (cancelEcho && AcousticEchoCanceler.isAvailable()) {
                    echo = AcousticEchoCanceler.create(record.getAudioSessionId());
                    if (echo != null) {
                        echo.setEnabled(true);
                    }
                    Log.i(TAG, "echo canceler " + (echo != null && echo.getEnabled()));
                }
                record.startRecording();
                AudioDeviceInfo used = record.getRoutedDevice();
                Log.i(TAG, "listening, microphone type " + (used == null ? "unknown" : used.getType()));
                short[] samples = new short[STEP];
                long busy = 0;
                int steps = 0;
                int loudest = 0;
                float best = 0;
                while (running) {
                    int count = record.read(samples, 0, STEP);
                    if (count < STEP) {
                        if (count < 0) {
                            throw new IllegalStateException("microphone error " + count);
                        }
                        continue;
                    }
                    long begin = SystemClock.elapsedRealtimeNanos();
                    float score = model.score(samples);
                    busy += SystemClock.elapsedRealtimeNanos() - begin;
                    best = Math.max(best, score);
                    for (short sample : samples) {
                        loudest = Math.max(loudest, Math.abs(sample));
                    }
                    if (score >= THRESHOLD && running) {
                        Log.i(TAG, String.format(Locale.US, "heard, score %.2f", score));
                        MAIN.post(() -> woken(this));
                        return;
                    }
                    if (++steps == 750) {      // once a minute
                        Log.i(TAG, String.format(Locale.US, "a minute: %.1f ms of 80, best %.2f, loudest %d",
                                busy / 1e6 / steps, best, loudest));
                        busy = 0;
                        steps = 0;
                        loudest = 0;
                        best = 0;
                    }
                }
            } finally {
                Log.i(TAG, "stopped listening");
                if (echo != null) {
                    echo.release();
                }
                record.release();
            }
        }

        /** Test aid: raw 16 kHz samples left in the private cache folder (adb run-as) are scored once. */
        private void testFile(Model model) throws IOException, OrtException {
            File file = new File(app.getCacheDir(), "wake_test.pcm");
            if (!file.exists()) {
                return;
            }
            ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(file.toPath())).order(ByteOrder.LITTLE_ENDIAN);
            file.delete();
            StringBuilder peaks = new StringBuilder();
            long begin = SystemClock.elapsedRealtime();
            int steps = 0;
            float peak = 0;
            short[] samples = new short[STEP];
            while (data.remaining() >= STEP * 2) {
                data.asShortBuffer().get(samples);
                data.position(data.position() + STEP * 2);
                peak = Math.max(peak, model.score(samples));
                if (++steps % 50 == 0) {      // every 4 seconds
                    peaks.append(String.format(Locale.US, " %.2f", peak));
                    peak = 0;
                }
            }
            Log.i(TAG, String.format(Locale.US, "test: %.1f ms a step, peaks%s",
                    (SystemClock.elapsedRealtime() - begin) / (double) Math.max(1, steps), peaks));
        }
    }

    /** One input is the sound, the others are what the model remembers from the previous step. */
    private static final class Model implements AutoCloseable {
        private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
        private final OrtSession session;
        private final Map<String, OnnxTensor> inputs = new HashMap<>();
        private final FloatBuffer sound = ByteBuffer.allocateDirect(STEP * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        private OrtSession.Result previous;

        Model(Context context) throws IOException, OrtException {
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            options.setIntraOpNumThreads(1);
            options.addConfigEntry("session.intra_op.allow_spinning", "0");
            // LiveKit's client turns these kernels off too: they returned wrong results on arm64
            options.addConfigEntry("mlas.disable_kleidiai", "1");
            session = environment.createSession(read(context), options);
            for (String name : session.getInputNames()) {
                TensorInfo info = (TensorInfo) session.getInputInfo().get(name).getInfo();
                int size = 1;
                for (long length : info.getShape()) {
                    size *= (int) length;
                }
                if (name.equals("chunk")) {
                    inputs.put(name, OnnxTensor.createTensor(environment, sound, info.getShape()));
                } else if (info.type == OnnxJavaType.INT64) {
                    inputs.put(name, OnnxTensor.createTensor(environment, LongBuffer.allocate(size), info.getShape()));
                } else {
                    inputs.put(name, OnnxTensor.createTensor(environment, FloatBuffer.allocate(size), info.getShape()));
                }
            }
            short[] silence = new short[STEP];
            for (int i = 0; i < WARM_UP_STEPS; i++) {
                score(silence);
            }
        }

        float score(short[] samples) throws OrtException {
            for (int i = 0; i < STEP; i++) {
                sound.put(i, samples[i] / 32768f);
            }
            OrtSession.Result result = session.run(inputs);
            float score = 0;
            for (Map.Entry<String, OnnxValue> output : result) {
                OnnxTensor value = (OnnxTensor) output.getValue();
                String name = output.getKey();
                if (name.endsWith("_out")) {
                    OnnxTensor old = inputs.put(name.substring(0, name.length() - 4), value);
                    if (previous == null) {
                        old.close();
                    }
                } else {
                    score = value.getFloatBuffer().get(0);
                }
            }
            if (previous != null) {
                previous.close();
            }
            previous = result;
            return score;
        }

        @Override
        public void close() throws OrtException {
            if (previous != null) {
                previous.close();
            }
            inputs.get("chunk").close();
            session.close();
        }

        private static byte[] read(Context context) throws IOException {
            try (InputStream in = context.getAssets().open("wake/ok_navi.onnx")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[65536];
                for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                    out.write(buffer, 0, n);
                }
                return out.toByteArray();
            }
        }
    }
}
