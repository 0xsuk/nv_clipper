package com.nvclipper.android;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * Knows the running guidance from the notification of Google Maps. Every other notification is
 * ignored. The same permission also lets DriveLogService see which song is playing.
 */
public class NavListener extends NotificationListenerService {
    static final String MAPS = "com.google.android.apps.maps";
    private static volatile Notification guidance;
    private final Handler handler = new Handler(Looper.getMainLooper());

    static ComponentName component(Context context) {
        return new ComponentName(context, NavListener.class);
    }

    static boolean isPermitted(Context context) {
        return context.getSystemService(NotificationManager.class).isNotificationListenerAccessGranted(component(context));
    }

    static boolean isGuiding() {
        return guidance != null;
    }

    /** Presses the notification's own button to end the guidance. */
    static boolean end() {
        Notification now = guidance;
        if (now == null || now.actions == null || now.actions.length == 0) {
            return false;
        }
        try {
            now.actions[0].actionIntent.send();
            return true;
        } catch (PendingIntent.CanceledException exc) {
            Log.w("NavListener", "guidance could not be ended", exc);
            return false;
        }
    }

    /** The next turn, the arrival time and the remaining way as a sentence, or null without guidance. */
    static String describe() {
        Notification now = guidance;
        if (now == null) {
            return null;
        }
        String title = text(now, Notification.EXTRA_TITLE);
        String[] parts = title.split("\\s*[·・]\\s*", 2);
        StringBuilder say = new StringBuilder();
        if (parts.length == 2) {
            say.append(parts[0].replaceAll("(?i)\\s*km", "キロ").replaceAll("(?i)\\s*m$", "メートル"))
                    .append("先、").append(parts[1]).append("。");
        } else if (!title.isEmpty()) {
            say.append(title).append("。");
        }
        String arrival = text(now, Notification.EXTRA_SUB_TEXT);
        java.util.regex.Matcher time = java.util.regex.Pattern.compile("(\\d+):(\\d+)").matcher(arrival);
        if (time.find()) {
            say.append("到着は").append(time.group(1)).append("時").append(Integer.parseInt(time.group(2))).append("分");
            int left = now.extras.getInt(Notification.EXTRA_PROGRESS_MAX) - now.extras.getInt(Notification.EXTRA_PROGRESS);
            if (left > 1000) {
                say.append("、残り").append(Math.round(left / 1000f)).append("キロ");
            }
            say.append("です。");
        }
        return say.length() == 0 ? "案内はまだ準備中です" : say.toString();
    }

    private static String text(Notification from, String key) {
        CharSequence value = from.extras.getCharSequence(key);
        return value == null ? "" : value.toString().trim();
    }

    private static boolean isGuidance(StatusBarNotification posted) {
        Notification notification = posted.getNotification();
        return posted.getPackageName().equals(MAPS) && posted.isOngoing()
                && (Notification.CATEGORY_NAVIGATION.equals(notification.category)
                || String.valueOf(notification.getGroup()).contains("navigation_status"));
    }

    @Override
    public void onListenerConnected() {
        for (StatusBarNotification posted : getActiveNotifications()) {
            onNotificationPosted(posted);
        }
    }

    @Override
    public void onListenerDisconnected() {
        guidance = null;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification posted) {
        if (isGuidance(posted)) {
            if (guidance == null) {
                Log.i("NavListener", "guidance seen");
            }
            guidance = posted.getNotification();
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification removed) {
        if (isGuidance(removed)) {
            guidance = null;
            Log.i("NavListener", "guidance gone");
            // Maps also takes the notification away for a moment and puts it back
            handler.removeCallbacksAndMessages(null);
            handler.postDelayed(() -> {
                if (guidance == null) {
                    Guidance.forget(this);
                }
            }, 15000);
        }
    }
}
