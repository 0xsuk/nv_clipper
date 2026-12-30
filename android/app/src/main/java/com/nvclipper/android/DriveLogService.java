package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;

/** Writes down the driven way and the songs heard on it while the monitor is connected. Stays on the phone. */
public class DriveLogService extends Service {
    private static final String CHANNEL = "drive";
    private static final int STEP_M = 15;
    private static final int WORST_ACCURACY_M = 40;

    private final LocationListener listener = this::onLocation;
    private DriveLog.Writer drive;
    private Location written;
    private String song = "";

    static void start(Context context) {
        if (Places.isPermitted(context)) {
            context.startForegroundService(new Intent(context, DriveLogService.class));
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, DriveLogService.class));
    }

    @SuppressLint("MissingPermission")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getString(R.string.drives), NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle(getString(R.string.drive_running))
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, DriveLogActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(2, notification);
            }
        } catch (RuntimeException exc) {
            Log.w("DriveLog", "not allowed now", exc);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (drive == null) {
            drive = new DriveLog.Writer(this);
            getSystemService(LocationManager.class).requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000, 0, listener, Looper.getMainLooper());
        }
        return START_NOT_STICKY;
    }

    private void onLocation(Location location) {
        Places.saw(location);
        if (location.hasSpeed()) {
            SpeedLight.onGpsSpeed(location.getSpeed() * 3.6);
        }
        if (location.getAccuracy() > WORST_ACCURACY_M) {
            return;
        }
        String playing = playing();
        boolean newSong = !playing.isEmpty() && !playing.equals(song);
        // Without the speed a parked car would wander around with the GPS error
        boolean moved = written == null || location.distanceTo(written) >= STEP_M && location.getSpeed() > 1;
        if (!moved && !newSong) {
            return;
        }
        try {
            if (moved) {
                drive.point(location);
                written = location;
            }
            if (newSong) {
                drive.song(location, playing);
                song = playing;
            }
        } catch (IOException exc) {
            Log.w("DriveLog", "could not write", exc);
        }
    }

    /** "title, tab, artist" of the running song, or empty. */
    private String playing() {
        try {
            for (MediaController player : getSystemService(MediaSessionManager.class)
                    .getActiveSessions(NavListener.component(this))) {
                MediaMetadata data = player.getMetadata();
                PlaybackState state = player.getPlaybackState();
                if (data == null || state == null || state.getState() != PlaybackState.STATE_PLAYING
                        || !MonitorApps.allowed(this).contains(player.getPackageName())) {
                    continue;
                }
                String title = data.getString(MediaMetadata.METADATA_KEY_TITLE);
                String artist = data.getString(MediaMetadata.METADATA_KEY_ARTIST);
                if (title != null) {
                    return DriveLog.plain(title) + "\t" + DriveLog.plain(artist == null ? "" : artist);
                }
            }
        } catch (SecurityException exc) {
            // songs are only known with notification access; the way is still kept
        }
        return "";
    }

    @Override
    public void onDestroy() {
        getSystemService(LocationManager.class).removeUpdates(listener);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
