package com.nvclipper.android;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Keeps our two accessibility services off while PayPay is in use, and switches on again the ones that were on.
 * Changing that setting needs a permission given once from a PC, and is all it is used for:
 *   adb shell pm grant com.nvclipper.android android.permission.WRITE_SECURE_SETTINGS
 */
public class PauseService extends Service {
    private static final String TAG = "Pause";
    private static final String CHANNEL = "pause";
    private static final String BACK_ON = "back on";
    private static final String KEY = "paused";
    private static final List<String> OURS = Arrays.asList("com.nvclipper.android/", "io.github.oxsuk.appvolume/");
    private static final long LOOK_MS = 2000;
    /** Paying can lead to a bank's app or the camera and back. */
    private static final long AWAY_MS = 30000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable look = this::look;
    private long lookedUntil;
    private long awaySince;
    private boolean inFront = true;

    static boolean isPermitted(Context context) {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    static void pause(Context context) {
        List<String> kept = new ArrayList<>();
        List<String> paused = new ArrayList<>();
        for (String name : enabled(context)) {
            (OURS.stream().anyMatch(name::startsWith) ? paused : kept).add(name);
        }
        if (!paused.isEmpty()) {      // written first, so that nothing is lost if the process dies
            prefs(context).edit().putString(KEY, String.join(":", paused)).commit();
            write(context, kept);
        }
        context.startForegroundService(new Intent(context, PauseService.class));
    }

    /** Also at the start of the app, in case the phone was restarted in between. */
    static void backOn(Context context) {
        String paused = prefs(context).getString(KEY, "");
        if (paused.isEmpty() || !isPermitted(context)) {
            return;
        }
        List<String> names = enabled(context);
        for (String name : paused.split(":")) {
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        write(context, names);
        prefs(context).edit().remove(KEY).apply();
    }

    private static List<String> enabled(Context context) {
        String all = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return all == null || all.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(all.split(":")));
    }

    private static void write(Context context, List<String> names) {
        Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", names));
        Settings.Secure.putInt(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, names.isEmpty() ? 0 : 1);
        Log.i(TAG, "services on: " + names.size());
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("pause", MODE_PRIVATE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getString(R.string.pay_label), NotificationManager.IMPORTANCE_LOW));
        PendingIntent back = PendingIntent.getService(this, 0, new Intent(this, PauseService.class).setAction(BACK_ON),
                PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_pay)
                .setContentTitle(getString(R.string.pay_paused))
                .setContentText(getString(R.string.pay_paused_detail))
                .addAction(new Notification.Action.Builder(null, getString(R.string.pay_back_on), back).build())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(3, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(3, notification);
        }
        handler.removeCallbacks(look);
        if (intent != null && BACK_ON.equals(intent.getAction())) {
            finish();
            return START_NOT_STICKY;
        }
        lookedUntil = System.currentTimeMillis();
        awaySince = SystemClock.elapsedRealtime();      // it still has to open
        inFront = false;
        handler.postDelayed(look, LOOK_MS);
        return START_STICKY;
    }

    private void look() {
        long now = System.currentTimeMillis();
        UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(lookedUntil, now);
        lookedUntil = now;
        UsageEvents.Event event = new UsageEvents.Event();
        boolean before = inFront;
        while (events != null && events.getNextEvent(event)) {
            boolean paypay = PayActivity.PAYPAY.equals(event.getPackageName());
            if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                inFront = paypay || inFront && getPackageName().equals(event.getPackageName());      // the monitor may show NV Clipper
            } else if (paypay && event.getEventType() == UsageEvents.Event.ACTIVITY_STOPPED) {
                inFront = false;
            }
        }
        if (inFront != before) {
            Log.i(TAG, inFront ? "PayPay in front" : "PayPay left");
            awaySince = SystemClock.elapsedRealtime();
        }
        if (!inFront && SystemClock.elapsedRealtime() - awaySince > AWAY_MS) {
            finish();
        } else {
            handler.postDelayed(look, LOOK_MS);
        }
    }

    private void finish() {
        backOn(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(look);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
