package com.nvclipper.android;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.MediaRoute2Info;
import android.media.MediaRouter2;
import android.media.RouteDiscoveryPreference;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Where all sound comes out. Android moves it to any USB sound adapter, also with nothing plugged
 * into it, and that can't be told apart; so an adapter is used only when the user asks for it.
 * Needs once: adb shell appops set --uid com.nvclipper.android MEDIA_ROUTING_CONTROL allow
 */
final class Output {
    static final String PHONE = "スマホ";
    static final String SPEAKER = "スピーカー";
    static final String MONITOR = "モニター";
    static final String BLUETOOTH = "ブルートゥース";
    static final String[] ALL = {PHONE, SPEAKER, MONITOR, BLUETOOTH};
    private static final String TAG = "Output";
    private static final int SETTLE_MS = 1500;
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static MediaRouter2 router;

    private Output() {
    }

    /** Returns null when done, or what to say. On the main thread. */
    static String choose(Context context, String place) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return "このスマホでは音の出口を替えられません";
        }
        try {
            for (String known : ALL) {
                if (place.startsWith(known)) {
                    return transfer(context.getApplicationContext(), known);
                }
            }
            return "どこから出すか分かりませんでした";
        } catch (SecurityException | IllegalArgumentException exc) {
            Log.w(TAG, "not permitted", exc);
            return "音の出口を替える許可がありません";
        }
    }

    /** A sound adapter was connected and Android moves the sound to it: take it back. */
    static void leaveAdapter(Context context) {
        HANDLER.postDelayed(() -> {
            if (choose(context, BLUETOOTH) != null) {
                choose(context, PHONE);
            }
        }, SETTLE_MS);
    }

    /** The outputs that are there now, the one in use first; empty until Android has listed them. */
    static List<String> connected(Context context) {
        List<String> found = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            prepare(context);
            if (router != null) {
                List<MediaRoute2Info> routes = new ArrayList<>(router.getSystemController().getSelectedRoutes());
                routes.addAll(router.getRoutes());
                for (MediaRoute2Info route : routes) {
                    for (String place : ALL) {
                        if (route.isSystemRoute() && matches(route.getType(), place) && !found.contains(place)) {
                            found.add(place);
                        }
                    }
                }
            }
        }
        return found;
    }

    @TargetApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private static String transfer(Context context, String place) {
        prepare(context);
        if (router == null) {
            return "音の出口を替える許可がありません";
        }
        List<MediaRoute2Info> routes = new ArrayList<>(router.getRoutes());
        routes.addAll(router.getSystemController().getSelectedRoutes());
        for (MediaRoute2Info route : routes) {
            if (route.isSystemRoute() && matches(route.getType(), place)) {
                Log.i(TAG, "sound to " + place + ", type " + route.getType());
                router.transferTo(route);
                return null;
            }
        }
        Log.i(TAG, place + " not among " + routes.size() + " routes");
        return place + "がつながっていません";
    }

    /** Ahead of the first use, because the list of outputs arrives a little later. */
    static void prepare(Context context) {
        if (router != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return;
        }
        try {
            router = MediaRouter2.getInstance(context.getApplicationContext(), "com.google.android.apps.youtube.music",
                    HANDLER::post, () -> router = null);
            router.registerRouteCallback(HANDLER::post, new MediaRouter2.RouteCallback() {
            }, new RouteDiscoveryPreference.Builder(
                    Collections.singletonList(MediaRoute2Info.FEATURE_LIVE_AUDIO), false).build());
        } catch (SecurityException | IllegalArgumentException exc) {
            Log.w(TAG, "not permitted", exc);
            router = null;
        }
    }

    private static boolean matches(int type, String place) {
        switch (place) {
            case PHONE:
                return type == MediaRoute2Info.TYPE_BUILTIN_SPEAKER;
            case SPEAKER:
                return type == MediaRoute2Info.TYPE_USB_HEADSET || type == MediaRoute2Info.TYPE_USB_DEVICE
                        || type == MediaRoute2Info.TYPE_WIRED_HEADSET || type == MediaRoute2Info.TYPE_WIRED_HEADPHONES;
            case MONITOR:
                return type == MediaRoute2Info.TYPE_HDMI;
            case BLUETOOTH:
                return type == MediaRoute2Info.TYPE_BLUETOOTH_A2DP || type == MediaRoute2Info.TYPE_BLE_HEADSET;
            default:
                return false;
        }
    }
}
