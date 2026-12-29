package com.nvclipper.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The kept drives: first a list, then one way with its songs. Drawn without a map, so nothing is asked online. */
public class DriveLogActivity extends Activity {
    private FrameLayout frame;
    private boolean showsOne;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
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
        songs.addView(line("‹  " + day(drive), 26, Look.TEXT, v -> showAll()));
        songs.addView(line(summary(drive), 16, Look.MUTED, null));
        for (int i = 0; i < drive.songs.size(); i++) {
            DriveLog.Song song = drive.songs.get(i);
            int index = i;
            TextView title = line(new SimpleDateFormat("H:mm", Locale.US).format(new Date(song.time)) + "   " + song.title,
                    20, Look.TEXT, v -> route.choose(index));
            songs.addView(title);
            songs.addView(line(song.artist, 15, Look.MUTED, v -> route.choose(index)));
        }
        songs.addView(line(getString(R.string.drive_open_map), 18, Look.MUTED_BRIGHT, v -> openMap(drive, route)));
        songs.addView(line(getString(R.string.drive_delete), 18, Look.MUTED, v -> new AlertDialog.Builder(this)
                .setMessage(getString(R.string.drive_delete_ask, day(drive)))
                .setPositiveButton(R.string.drive_delete, (dialog, which) -> {
                    drive.file.delete();
                    showAll();
                })
                .setNegativeButton(android.R.string.cancel, null).show()));
        boolean wide = getResources().getConfiguration().screenWidthDp > getResources().getConfiguration().screenHeightDp;
        LinearLayout both = new LinearLayout(this);
        both.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        both.addView(route, new LinearLayout.LayoutParams(wide ? 0 : -1, wide ? -1 : 0, 3));
        both.addView(scroll(songs), new LinearLayout.LayoutParams(wide ? 0 : -1, wide ? -1 : 0, 2));
        show(both);
    }

    private void openMap(DriveLog.Drive drive, RouteView route) {
        DriveLog.Point at = drive.points.get(route.chosen < 0 ? 0 : drive.songs.get(route.chosen).from);
        String place = String.format(Locale.US, "%.6f,%.6f", at.latitude, at.longitude);
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + place + "?q=" + place)).setPackage(NavListener.MAPS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static String day(DriveLog.Drive drive) {
        return new SimpleDateFormat("M月d日 E  H:mm", Locale.JAPAN).format(new Date(drive.points.get(0).time));
    }

    private String summary(DriveLog.Drive drive) {
        long minutes = (drive.points.get(drive.points.size() - 1).time - drive.points.get(0).time) / 60000;
        return getString(R.string.drive_summary, drive.meters / 1000, minutes, drive.songs.size());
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

    /** The way as a line; a dot for each song, and the chosen song's part in red. */
    private static final class RouteView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final DriveLog.Drive drive;
        private int chosen = -1;

        RouteView(Context context, DriveLog.Drive drive) {
            super(context);
            this.drive = drive;
        }

        void choose(int song) {
            chosen = chosen == song ? -1 : song;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            double north = -90;
            double south = 90;
            double east = -180;
            double west = 180;
            for (DriveLog.Point point : drive.points) {
                north = Math.max(north, point.latitude);
                south = Math.min(south, point.latitude);
                east = Math.max(east, point.longitude);
                west = Math.min(west, point.longitude);
            }
            double narrow = Math.cos(Math.toRadians((north + south) / 2));      // a degree of longitude is shorter
            float edge = Math.min(getWidth(), getHeight()) * 0.1f;
            double scale = Math.min((getWidth() - 2 * edge) / Math.max(1e-4, (east - west) * narrow),
                    (getHeight() - 2 * edge) / Math.max(1e-4, north - south));
            float[] x = new float[drive.points.size()];
            float[] y = new float[x.length];
            for (int i = 0; i < x.length; i++) {
                DriveLog.Point point = drive.points.get(i);
                x[i] = (float) (getWidth() / 2f + (point.longitude - (east + west) / 2) * narrow * scale);
                y[i] = (float) (getHeight() / 2f - (point.latitude - (north + south) / 2) * scale);
            }
            float density = getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            stroke(canvas, x, y, 0, x.length - 1, Look.TEXT, 3 * density);
            if (chosen >= 0) {
                int to = chosen + 1 < drive.songs.size() ? drive.songs.get(chosen + 1).from : x.length - 1;
                stroke(canvas, x, y, drive.songs.get(chosen).from, to, Look.RED, 5 * density);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(Look.medium(getContext()));
            paint.setTextSize(15 * density);
            float free = -1e9f;
            float before = -1e9f;
            for (int i = 0; i < drive.songs.size(); i++) {
                int at = drive.songs.get(i).from;
                paint.setColor(i == chosen ? Look.RED : Look.TEXT);
                canvas.drawCircle(x[at], y[at], 5 * density, paint);
                boolean room = Math.hypot(x[at] - free, y[at] - before) > 60 * density;
                if (i == chosen || chosen < 0 && room) {
                    String title = drive.songs.get(i).title;
                    float width = paint.measureText(title);
                    float left = x[at] + 12 * density + width > getWidth() ? x[at] - 12 * density - width : x[at] + 12 * density;
                    canvas.drawText(title, Math.max(4, left), y[at] + 5 * density, paint);
                    free = x[at];
                    before = y[at];
                }
            }
        }

        private void stroke(Canvas canvas, float[] x, float[] y, int from, int to, int color, float width) {
            Path path = new Path();
            path.moveTo(x[from], y[from]);
            for (int i = from + 1; i <= to; i++) {
                path.lineTo(x[i], y[i]);
            }
            paint.setColor(color);
            paint.setStrokeWidth(width);
            canvas.drawPath(path, paint);
        }
    }
}
