package com.nvclipper.android;

import android.content.Context;
import android.graphics.Rect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Which app stands where: one or two side by side on the monitor, and perhaps one on the phone. */
final class MonitorLayout {
    static final String CLIPPER = "クリッパー";
    static final String MAPS = "マップ";
    static final String MUSIC = "音楽";
    private static final String ON_PHONE = "@スマホ";
    private static final int NARROWEST = 30;

    /** From left to right */
    final List<String> panes;
    final List<String> onPhone;
    final int leftPercent;

    private MonitorLayout(List<String> panes, List<String> onPhone, int leftPercent) {
        this.panes = Collections.unmodifiableList(panes);
        this.onPhone = Collections.unmodifiableList(onPhone);
        this.leftPercent = Math.max(NARROWEST, Math.min(100 - NARROWEST, leftPercent));
    }

    static MonitorLayout single(String packageName) {
        return new MonitorLayout(Collections.singletonList(packageName), Collections.emptyList(), 50);
    }

    /** Reads the assistant's order such as "クリッパー+マップ" or "マップ+音楽+クリッパー@スマホ"; null when it makes no sense. */
    static MonitorLayout parse(Context context, String order, int leftPercent) {
        List<String> panes = new ArrayList<>();
        List<String> onPhone = new ArrayList<>();
        for (String part : order.split("[+＋]")) {
            boolean phone = part.trim().endsWith(ON_PHONE);
            String name = packageOf(context, part.replace(ON_PHONE, "").trim());
            if (name == null || panes.contains(name) || onPhone.contains(name)) {
                return null;
            }
            (phone ? onPhone : panes).add(name);
        }
        return panes.size() > 2 || onPhone.size() > 1 || panes.isEmpty() ? null
                : new MonitorLayout(panes, onPhone, leftPercent);
    }

    private static String packageOf(Context context, String name) {
        switch (name) {
            case CLIPPER:
                return context.getPackageName();
            case MAPS:
                return "com.google.android.apps.maps";
            case MUSIC:
                return "com.google.android.apps.youtube.music";
            default:
                return MonitorApps.added(context).get(name);
        }
    }

    /** The part of the free area for this app; everything when it has no fixed place. */
    Rect place(String packageName, Rect area) {
        Rect place = new Rect(area);
        int index = panes.indexOf(packageName);
        if (panes.size() == 2 && index >= 0) {
            int middle = area.left + area.width() * leftPercent / 100;
            if (index == 0) {
                place.right = middle;
            } else {
                place.left = middle;
            }
        }
        return place;
    }
}
