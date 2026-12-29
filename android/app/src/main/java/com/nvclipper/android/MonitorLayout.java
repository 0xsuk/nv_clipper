package com.nvclipper.android;

import android.content.Context;
import android.graphics.Rect;

import java.util.ArrayList;
import java.util.Arrays;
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

    /** This app on the side that was named, beside what is there already, or else beside NV Clipper. */
    MonitorLayout with(Context context, String packageName, String side) {
        if (side.equals("全画面")) {
            return single(packageName);
        }
        boolean left = side.equals("左");
        String other = context.getPackageName();
        // The pane on the other side stays; when it is this app that has to change sides, the remaining one does
        for (int i = 0; i < panes.size(); i++) {
            String pane = panes.get(left ? i : panes.size() - 1 - i);
            if (!pane.equals(packageName)) {
                other = pane;
            }
        }
        List<String> both = left ? Arrays.asList(packageName, other) : Arrays.asList(other, packageName);
        List<String> phone = new ArrayList<>(onPhone);
        phone.removeAll(both);
        return new MonitorLayout(both, phone, panes.size() == 2 ? leftPercent : 50);
    }

    /** NV Clipper alone is shown without any bar above it; everything else is a window that can be moved. */
    boolean isFullScreen(Context context, String packageName) {
        return panes.size() == 1 && panes.contains(packageName) && packageName.equals(context.getPackageName());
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
