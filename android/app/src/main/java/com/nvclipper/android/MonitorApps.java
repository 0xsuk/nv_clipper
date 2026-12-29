package com.nvclipper.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.view.Display;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The apps that may be used on the external monitor, and how to find that monitor. */
final class MonitorApps {
    private static final String PREFS = "monitor";
    private static final String KEY_ALLOWED = "allowed";
    private static final List<String> DEFAULTS = Arrays.asList(
            "com.google.android.apps.maps",
            "com.google.android.apps.youtube.music"
    );

    private MonitorApps() {
    }

    /** Allowed packages without NV Clipper itself, which is always allowed. */
    static Set<String> allowed(Context context) {
        String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ALLOWED, null);
        Set<String> result = new LinkedHashSet<>();
        if (saved == null) {
            result.addAll(DEFAULTS);
        } else {
            for (String name : saved.split(",")) {
                if (!name.isEmpty()) {
                    result.add(name);
                }
            }
        }
        return result;
    }

    /** The apps added in the settings, by the name the user says; Maps and music have fixed names of their own. */
    static Map<String, String> added(Context context) {
        Map<String, String> found = new LinkedHashMap<>();
        PackageManager packages = context.getPackageManager();
        for (String name : allowed(context)) {
            if (!DEFAULTS.contains(name)) {
                try {
                    String label = String.valueOf(packages.getApplicationLabel(packages.getApplicationInfo(name, 0)));
                    found.put(label.replaceAll("[+＋@\\s]+", " ").trim(), name);
                } catch (PackageManager.NameNotFoundException exc) {
                    // removed from the phone
                }
            }
        }
        return found;
    }

    /** Any app on the phone by its name, or null. Looked up here, so the list of apps never leaves the phone. */
    static String installed(Context context, String label) {
        String wanted = plain(label);
        if (wanted.isEmpty()) {
            return null;
        }
        for (ResolveInfo app : launchable(context)) {
            if (plain(String.valueOf(app.loadLabel(context.getPackageManager()))).equals(wanted)) {
                return app.activityInfo.packageName;
            }
        }
        return null;
    }

    private static String plain(String label) {
        return label.replaceAll("[+＋@\\s]+", "").toLowerCase(Locale.ROOT);
    }

    static void save(Context context, Set<String> packages) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ALLOWED, String.join(",", packages)).apply();
    }

    static void listen(Context context, android.content.SharedPreferences.OnSharedPreferenceChangeListener listener) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(listener);
    }

    static void unlisten(Context context, android.content.SharedPreferences.OnSharedPreferenceChangeListener listener) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(listener);
    }

    static List<ResolveInfo> launchable(Context context) {
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        return new ArrayList<>(context.getPackageManager().queryIntentActivities(query, 0));
    }

    static boolean isLauncher(Context context, String packageName) {
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName);
        return !context.getPackageManager().queryIntentActivities(query, 0).isEmpty();
    }

    static boolean isActivity(Context context, String packageName, CharSequence className) {
        if (className == null) {
            return false;
        }
        try {
            context.getPackageManager().getActivityInfo(new ComponentName(packageName, className.toString()), 0);
            return true;
        } catch (PackageManager.NameNotFoundException exc) {
            return false;
        }
    }

    /** The wired monitor, or null. Private virtual displays (recording, casting inside apps) are skipped. */
    static Display findMonitor(Context context) {
        DisplayManager manager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        for (Display display : manager.getDisplays()) {
            int flags = display.getFlags();
            if (display.getDisplayId() != Display.DEFAULT_DISPLAY
                    && (flags & Display.FLAG_PRESENTATION) != 0
                    && (flags & Display.FLAG_PRIVATE) == 0) {
                return display;
            }
        }
        return null;
    }
}
