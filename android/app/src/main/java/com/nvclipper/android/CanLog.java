package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Writes down what the car says next to the GPS speed, to find out afterwards which frame carries the speed.
 * One file for each connection in files/can, a line for each event, times in ms since the phone started:
 *   C time id data      a frame, each id at most ten times a second
 *   G time km/h m/s     the GPS speed and its accuracy; no places are kept
 */
final class CanLog {
    private static final String TAG = "CanLog";
    private static final long STEP_MS = 95;
    private static final long FLUSH_MS = 2000;
    private static final long GPS_FRESH_MS = 3000;
    private static final long MOST_BYTES = 500L << 20;

    private static CanLog running;

    private final Context context;
    private final GZIPOutputStream out;
    private final Map<Integer, Long> lastAt = new HashMap<>();
    private final LocationListener listener = this::onLocation;
    private long flushedAt;
    private long gpsAt = -GPS_FRESH_MS;
    private long frames;
    private boolean closed;

    private CanLog(Context context, File file) throws IOException {
        this.context = context;
        // A sync flush leaves a readable file even when the power goes away
        out = new GZIPOutputStream(new BufferedOutputStream(new FileOutputStream(file)), 8192, true);
    }

    @SuppressLint("MissingPermission")
    static synchronized void start(Context any) {
        stop();
        Context context = any.getApplicationContext();
        File folder = new File(context.getFilesDir(), "can");
        folder.mkdirs();
        makeRoom(folder);
        File file = new File(folder, new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt.gz");
        try {
            running = new CanLog(context, file);
            Log.i(TAG, "writing " + file.getName());
        } catch (IOException exc) {
            Log.w(TAG, "could not start", exc);
            return;
        }
        if (Places.isPermitted(context)) {
            context.getSystemService(LocationManager.class).requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 500, 0, running.listener, Looper.getMainLooper());
        }
    }

    static synchronized void stop() {
        if (running != null) {
            running.close();
            running = null;
        }
    }

    /** On the reader thread, for every frame. */
    static synchronized void onFrame(int id, int[] data) {
        if (running != null) {
            running.frame(id, data);
        }
    }

    /** For the corner of the screen: whether this drive will be of use. */
    static synchronized int state() {
        return running == null || running.closed ? R.string.link_none
                : running.frames == 0 ? R.string.link_waiting
                : SystemClock.elapsedRealtime() - running.gpsAt > GPS_FRESH_MS ? R.string.link_no_gps : R.string.link_recording;
    }

    private void frame(int id, int[] data) {
        long now = SystemClock.elapsedRealtime();
        frames++;
        Long last = lastAt.get(id);
        if (last != null && now - last < STEP_MS) {
            return;
        }
        lastAt.put(id, now);
        StringBuilder line = new StringBuilder(40).append("C ").append(now).append(' ').append(Integer.toHexString(id)).append(' ');
        for (int value : data) {
            line.append(Character.forDigit(value >> 4, 16)).append(Character.forDigit(value & 15, 16));
        }
        write(line.toString(), now);
    }

    private void onLocation(Location location) {
        synchronized (CanLog.class) {
            if (location.hasSpeed()) {
                gpsAt = SystemClock.elapsedRealtime();
                write(String.format(Locale.US, "G %d %.2f %.2f", location.getElapsedRealtimeNanos() / 1_000_000,
                        location.getSpeed() * 3.6, location.getSpeedAccuracyMetersPerSecond()), gpsAt);
            }
        }
    }

    private void write(String line, long now) {
        if (closed) {
            return;
        }
        try {
            out.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
            if (now - flushedAt > FLUSH_MS) {
                flushedAt = now;
                out.flush();
            }
        } catch (IOException exc) {
            Log.w(TAG, "could not write", exc);
            close();
        }
    }

    private void close() {
        if (closed) {
            return;
        }
        closed = true;
        context.getSystemService(LocationManager.class).removeUpdates(listener);
        try {
            out.close();
        } catch (IOException exc) {
            Log.w(TAG, "could not close", exc);
        }
        Log.i(TAG, frames + " frames seen");
    }

    /** Old logs go first; the names sort by time. */
    private static void makeRoom(File folder) {
        File[] files = folder.listFiles((where, name) -> name.endsWith(".txt.gz"));
        if (files == null) {
            return;
        }
        Arrays.sort(files);
        long size = 0;
        for (int i = files.length - 1; i >= 0; i--) {
            size += files[i].length();
            if (size > MOST_BYTES) {
                files[i].delete();
            }
        }
    }
}
