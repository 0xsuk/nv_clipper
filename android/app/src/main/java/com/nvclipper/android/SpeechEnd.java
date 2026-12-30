package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * Tells a voice from the noise of the road, which loudness alone cannot: it kept the recording open in the car.
 * Listens beside the recorder with the Silero model (assets/speech, MIT). Nothing is kept or sent.
 */
final class SpeechEnd {
    private static final String TAG = "NvSpeech";
    private static final int RATE = 16000;
    private static final int STEP = 512;            // the model takes 32 ms at a time, after the last 4 ms before
    private static final int BEFORE = 64;
    private static final float STARTS_AT = 0.5f;
    private static final float STAYS_AT = 0.35f;
    private static final float LOUD = 150 / 32768f;
    private static final float GAIN = 4;            // the user sits an arm's length away
    /** Two high-pass filters at 200 Hz, below which the road is loudest */
    private static final double COS = Math.cos(2 * Math.PI * 200 / RATE);
    private static final double ALPHA = Math.sin(2 * Math.PI * 200 / RATE) / Math.sqrt(2);

    private volatile boolean running = true;
    private volatile boolean working;
    private volatile long lastVoiceMs;
    private volatile int voicedMs;
    private volatile long lastLoudMs;
    private volatile int loudTimes;
    private final long ignoreUntilMs;

    /** Sound before ignoreUntilMs (elapsedRealtime) is our own tone. */
    SpeechEnd(Context context, long ignoreUntilMs) {
        this.ignoreUntilMs = ignoreUntilMs;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                listen(app);
            } catch (OrtException | IOException | RuntimeException exc) {
                Log.w(TAG, "stopped", exc);
            }
            working = false;
        }, "speech-end").start();
    }

    /** False until the model runs, and when it can't: then loudness has to do. */
    boolean isWorking() {
        return working;
    }

    int voicedMs() {
        return voicedMs;
    }

    long lastVoiceMs() {
        return lastVoiceMs;
    }

    /** How often it was clearly louder than usual, for a voice that the model can't make out in the noise. */
    int loudTimes() {
        return loudTimes;
    }

    long lastLoudMs() {
        return lastLoudMs;
    }

    void stop() {
        running = false;
    }

    @SuppressLint("MissingPermission")
    private void listen(Context context) throws OrtException, IOException {
        OrtEnvironment environment = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(1);
        options.addConfigEntry("session.intra_op.allow_spinning", "0");
        options.addConfigEntry("mlas.disable_kleidiai", "1");      // see WakeListener
        FloatBuffer sound = floats(BEFORE + STEP);
        FloatBuffer state = floats(2 * 128);
        AudioRecord record = null;
        try (OrtSession session = environment.createSession(model(context), options);
                OnnxTensor input = OnnxTensor.createTensor(environment, sound, new long[]{1, BEFORE + STEP});
                OnnxTensor memory = OnnxTensor.createTensor(environment, state, new long[]{2, 1, 128});
                OnnxTensor rate = OnnxTensor.createTensor(environment, LongBuffer.wrap(new long[]{RATE}), new long[0])) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("input", input);
            inputs.put("state", memory);
            inputs.put("sr", rate);
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(STEP * 2 * 16, AudioRecord.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)));
            record.setPreferredDevice(Mic.device(context));
            record.startRecording();
            short[] samples = new short[STEP];
            double[][] past = new double[2][4];
            boolean voice = false;
            boolean anySound = false;
            float best = 0;
            List<Float> levels = new ArrayList<>();
            float peak = 0;
            int steps = 0;
            while (running) {
                int count = record.read(samples, 0, STEP);
                if (count < 0) {
                    throw new IllegalStateException("microphone error " + count);
                }
                if (count < STEP) {
                    continue;
                }
                for (int i = 0; i < BEFORE; i++) {
                    sound.put(i, sound.get(STEP + i));
                }
                for (int i = 0; i < STEP; i++) {
                    anySound |= samples[i] != 0;
                    double value = highPass(highPass(samples[i] / 32768.0, past[0]), past[1]);
                    peak = Math.max(peak, (float) Math.abs(value));
                    value *= GAIN;
                    sound.put(BEFORE + i, (float) Math.max(-1, Math.min(1, value)));
                }
                float score;
                try (OrtSession.Result result = session.run(inputs)) {
                    score = ((OnnxTensor) result.get("output").get()).getFloatBuffer().get(0);
                    state.duplicate().put(((OnnxTensor) result.get("stateN").get()).getFloatBuffer());
                }
                working = anySound;      // Android gives silence to a microphone it takes away
                long now = SystemClock.elapsedRealtime();
                if (now < ignoreUntilMs) {
                    peak = 0;
                    continue;
                }
                if (++steps % 3 == 0) {      // about every 0.1 s
                    levels.add(peak);
                    if (peak > Math.max(LOUD, usual(levels) * 2)) {
                        loudTimes++;
                        lastLoudMs = now;
                    }
                    peak = 0;
                }
                best = Math.max(best, score);
                voice = score > (voice ? STAYS_AT : STARTS_AT);
                if (voice) {
                    voicedMs += STEP * 1000 / RATE;
                    lastVoiceMs = now;
                }
            }
            Log.i(TAG, "voice for " + voicedMs + " ms, best " + best + ", loud " + loudTimes + " times, usual " + Math.round(usual(levels) * 32768) + ", sound " + anySound);
        } finally {
            if (record != null) {
                record.release();
            }
        }
    }

    /** The noise between the words: a quarter of the time it was quieter than this. */
    private static float usual(List<Float> levels) {
        List<Float> sorted = new ArrayList<>(levels);
        Collections.sort(sorted);
        return sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 4);
    }

    private static double highPass(double value, double[] past) {
        double out = ((1 + COS) / 2 * (value - 2 * past[0] + past[1]) + 2 * COS * past[2] - (1 - ALPHA) * past[3]) / (1 + ALPHA);
        past[1] = past[0];
        past[0] = value;
        past[3] = past[2];
        past[2] = out;
        return out;
    }

    private static FloatBuffer floats(int size) {
        return ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static byte[] model(Context context) throws IOException {
        try (InputStream in = context.getAssets().open("speech/silero_vad.onnx")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] part = new byte[65536];
            for (int count = in.read(part); count > 0; count = in.read(part)) {
                out.write(part, 0, count);
            }
            return out.toByteArray();
        }
    }
}
