package com.nvclipper.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The kept drives: first a list, then one way with its songs. The map comes from DriveMap. */
public class DriveLogActivity extends Activity {
    /** The part of a wide screen that the songs take */
    private static final float PANEL = 0.32f;

    private FrameLayout frame;
    private boolean showsOne;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            if (getWindowManager().getDefaultDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) {
                // The window may or may not reach behind our bar
                int below = getWindowManager().getMaximumWindowMetrics().getBounds().bottom
                        - getWindowManager().getCurrentWindowMetrics().getBounds().bottom;
                bottom = Math.max(bottom, dp(MonitorGuardService.BAR_DP) - below);
            }
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), bottom);
            return insets;
        });
        setContentView(frame);
        showAll();
    }

    @Override
    public void onBackPressed() {
        if (showsOne) {
            showAll();
        } else {
            super.onBackPressed();
        }
    }

    private void showAll() {
        showsOne = false;
        LinearLayout list = column();
        list.addView(line(getString(R.string.drives), 32, Look.TEXT, null));
        List<DriveLog.Drive> drives = DriveLog.all(this);
        if (drives.isEmpty()) {
            list.addView(line(getString(R.string.drives_none), 18, Look.MUTED, null));
        }
        for (DriveLog.Drive drive : drives) {
            list.addView(line(day(drive), 24, Look.TEXT, v -> showOne(drive)));
            list.addView(line(summary(drive), 16, Look.MUTED, v -> showOne(drive)));
        }
        show(scroll(list));
    }

    private void showOne(DriveLog.Drive drive) {
        showsOne = true;
        RouteView route = new RouteView(this, drive);
        LinearLayout songs = column();
        songs.addView(line("‹  " + day(drive), 24, Look.TEXT, v -> showAll()));
        LinearLayout numbers = new LinearLayout(this);
        numbers.addView(number(String.format(Locale.US, "%.1f", drive.meters / 1000), "km"));
        numbers.addView(number(String.valueOf(minutes(drive)), getString(R.string.drive_minutes)));
        numbers.addView(number(String.valueOf(Math.round(drive.fastest * 3.6f)), getString(R.string.drive_fastest)));
        songs.addView(numbers);
        for (int i = 0; i < drive.songs.size(); i++) {
            songs.addView(song(drive.songs.get(i), i, route));
        }
        songs.addView(line(getString(R.string.drive_open_map), 18, Look.MUTED_BRIGHT, v -> openMap(drive, route)));
        songs.addView(line(getString(R.string.drive_delete), 18, Look.MUTED, v -> new AlertDialog.Builder(this)
                .setMessage(getString(R.string.drive_delete_ask, day(drive)))
                .setPositiveButton(R.string.drive_delete, (dialog, which) -> {
                    drive.file.delete();
                    DriveMap.delete(this, drive);
                    showAll();
                })
                .setNegativeButton(android.R.string.cancel, null).show()));
        boolean wide = getResources().getConfiguration().screenWidthDp > getResources().getConfiguration().screenHeightDp;
        ViewGroup both;
        if (wide) {      // the map goes on behind the songs and fades out
            both = new FrameLayout(this);
            route.setPanel(PANEL);
            both.addView(route, new FrameLayout.LayoutParams(-1, -1));
            int width = Math.round(getWindow().getDecorView().getWidth() * PANEL);
            both.addView(scroll(songs), new FrameLayout.LayoutParams(width, -1, Gravity.END));
        } else {
            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            column.addView(route, new LinearLayout.LayoutParams(-1, 0, 3));
            column.addView(scroll(songs), new LinearLayout.LayoutParams(-1, 0, 2));
            both = column;
        }
        show(both);
        new Thread(() -> {
            DriveMap map = DriveMap.load(getApplicationContext(), drive);
            runOnUiThread(() -> route.setMap(map));
        }, "drive map").start();
    }

    private View number(String value, String unit) {
        LinearLayout both = new LinearLayout(this);
        both.setOrientation(LinearLayout.VERTICAL);
        both.setPadding(0, dp(6), dp(26), dp(14));
        both.addView(Look.text(this, value, 46, Look.TEXT, Look.semiBold(this)));
        both.addView(Look.text(this, unit, 14, Look.MUTED, Look.medium(this)));
        return both;
    }

    private View song(DriveLog.Song song, int index, RouteView route) {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(8), 0, dp(8));
        row.addView(Look.text(this, new SimpleDateFormat("H:mm", Locale.US).format(new Date(song.time)), 18, Look.MUTED,
                Look.medium(this)), new LinearLayout.LayoutParams(dp(56), -2));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.addView(Look.text(this, song.title, 19, Look.TEXT, Look.semiBold(this)));
        names.addView(Look.text(this, song.artist, 14, Look.MUTED, Look.medium(this)));
        row.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> route.choose(index));
        return row;
    }

    private static long minutes(DriveLog.Drive drive) {
        return (drive.points.get(drive.points.size() - 1).time - drive.points.get(0).time) / 60000;
    }

    private void openMap(DriveLog.Drive drive, RouteView route) {
        DriveLog.Point at = drive.points.get(route.chosen() < 0 ? 0 : drive.songs.get(route.chosen()).from);
        String place = String.format(Locale.US, "%.6f,%.6f", at.latitude, at.longitude);
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + place + "?q=" + place)).setPackage(NavListener.MAPS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static String day(DriveLog.Drive drive) {
        return new SimpleDateFormat("M月d日 E  H:mm", Locale.JAPAN).format(new Date(drive.points.get(0).time));
    }

    private String summary(DriveLog.Drive drive) {
        return getString(R.string.drive_summary, drive.meters / 1000, minutes(drive), drive.songs.size());
    }

    private void show(View view) {
        frame.removeAllViews();
        frame.addView(view, new FrameLayout.LayoutParams(-1, -1));
    }

    private ScrollView scroll(View inside) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(inside);
        return scroll;
    }

    private LinearLayout column() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(24), dp(14), dp(24), dp(24));
        return list;
    }

    private TextView line(String text, int size, int color, View.OnClickListener tap) {
        TextView view = Look.text(this, text, size, color, size > 20 ? Look.semiBold(this) : Look.medium(this));
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setPadding(0, dp(size > 17 ? 12 : 0), 0, dp(4));
        if (tap != null) {
            view.setOnClickListener(tap);
        }
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
