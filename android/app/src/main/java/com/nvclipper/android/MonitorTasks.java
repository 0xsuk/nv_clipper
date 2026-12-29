package com.nvclipper.android;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The apps already open on the monitor and where they stand. Android tells this only to holders of
 * two permissions, granted once from a PC: DUMP (see AppVolume) and
 *   adb shell pm grant com.nvclipper.android android.permission.PACKAGE_USAGE_STATS
 */
final class MonitorTasks {
    private static final Pattern DISPLAY = Pattern.compile("^Display #(\\d+)");
    private static final Pattern TASK = Pattern.compile("^ +\\* Task\\{\\S+ #(\\d+) type=standard (?:A=\\d+:|I=)([\\w.]+)");

    private static final Pattern BOUNDS = Pattern.compile("mBounds=Rect\\((-?\\d+), (-?\\d+) - (-?\\d+), (-?\\d+)\\)");

    static final class Entry {
        final int id;
        final Rect bounds;
        /** True full screen has no title bar; a maximized window has one. */
        final boolean fullScreen;

        Entry(int id, boolean fullScreen, Rect bounds) {
            this.id = id;
            this.fullScreen = fullScreen;
            this.bounds = bounds;
        }
    }

    private MonitorTasks() {
    }

    static boolean isPermitted(Context context) {
        return AppVolume.isPermitted(context)
                && context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** The front window comes first. */
    static Map<String, Entry> list(Context context, int displayId) {
        Map<String, Entry> found = new LinkedHashMap<>();
        if (!isPermitted(context)) {
            return found;
        }
        try {
            Process process = new ProcessBuilder("dumpsys", "activity", "activities").redirectErrorStream(true).start();
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                boolean here = false;
                String name = null;
                int id = 0;
                boolean fullScreen = false;
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    Matcher display = DISPLAY.matcher(line);
                    if (display.find()) {
                        here = Integer.parseInt(display.group(1)) == displayId;
                    }
                    Matcher task = TASK.matcher(line);
                    if (here && task.find()) {
                        name = task.group(2);
                        id = Integer.parseInt(task.group(1));
                        fullScreen = line.contains(" mode=fullscreen");
                    }
                    Matcher bounds = BOUNDS.matcher(line);
                    if (here && name != null && bounds.find()) {
                        found.putIfAbsent(name, new Entry(id, fullScreen, new Rect(
                                Integer.parseInt(bounds.group(1)), Integer.parseInt(bounds.group(2)),
                                Integer.parseInt(bounds.group(3)), Integer.parseInt(bounds.group(4)))));
                        name = null;
                    }
                }
            }
        } catch (IOException exc) {
            Log.w("MonitorGuard", "could not list the windows", exc);
        }
        return found;
    }
}
