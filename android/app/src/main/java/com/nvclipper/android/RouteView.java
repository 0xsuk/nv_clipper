package com.nvclipper.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** A drive glowing on a dark map: the colour is the speed, a ring is where a song began. */
final class RouteView extends View {
    private static final int GROUND = Color.parseColor("#050706");
    private static final int WATER = Color.parseColor("#0D1C24");
    private static final int RIVER = Color.parseColor("#0F232D");
    private static final int RAIL = Color.parseColor("#2A2F2D");
    private static final int[] ROADS = {Color.parseColor("#262C29"), Color.parseColor("#2F3733"),
            Color.parseColor("#3A4440"), Color.parseColor("#485450"), Color.parseColor("#54615C")};
    private static final float[] ROAD_WIDTHS = {1.1f, 1.6f, 2.2f, 2.8f, 3.4f};
    /** Where the map fades out beside the list */
    private static final int FADE_DP = 50;
    private static final int PLACE = Color.parseColor("#7C8682");
    private static final int PEAK = Color.parseColor("#5E6864");
    /** Slow to fast */
    private static final int[] HEAT = {Color.rgb(120, 20, 16), Look.RED, Color.rgb(255, 150, 70), Color.rgb(255, 240, 215)};
    private static final float[] HEAT_AT = {0, 0.45f, 0.8f, 1};
    /** m/s; a drive in slow streets only must not look fast */
    private static final float FAST_AT_LEAST = 40 / 3.6f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DriveLog.Drive drive;
    private final float density;
    private float panel;
    private int chosen = -1;
    private DriveMap map;
    private boolean asked;
    private DriveMap.View view;
    private float[] x;
    private float[] y;
    private Bitmap ground;

    RouteView(Context context, DriveLog.Drive drive) {
        super(context);
        this.drive = drive;
        density = getResources().getDisplayMetrics().density;
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    /** The part of the width on the right that is kept free for the list. */
    void setPanel(float part) {
        panel = part;
    }

    /** Null when there is none. */
    void setMap(DriveMap map) {
        this.map = map;
        asked = true;
        drawGround();
        invalidate();
    }

    void choose(int song) {
        chosen = chosen == song ? -1 : song;
        invalidate();
    }

    int chosen() {
        return chosen;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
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
        float free = width * (1 - panel);
        float edge = Math.min(free, height) * 0.12f;
        double narrow = Math.cos(Math.toRadians((north + south) / 2));
        double scale = Math.min((free - 2 * edge) / Math.max(1e-3, (east - west) * narrow),
                (height - 2 * edge) / Math.max(1e-3, north - south));
        view = new DriveMap.View((north + south) / 2, (east + west) / 2, scale, free / 2, height / 2f);
        x = new float[drive.points.size()];
        y = new float[x.length];
        for (int i = 0; i < x.length; i++) {
            x[i] = view.x(drive.points.get(i).longitude);
            y[i] = view.y(drive.points.get(i).latitude);
        }
        drawGround();
    }

    /** Thousands of roads: drawn once and kept. */
    private void drawGround() {
        ground = null;
        if (map == null || view == null || getWidth() == 0 || getHeight() == 0) {
            return;
        }
        ground = Bitmap.createBitmap(getWidth(), getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(ground);
        canvas.drawColor(GROUND);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(WATER);
        canvas.drawPath(view.path(map.lines.get(DriveMap.WATER)), paint);
        paint.setStyle(Paint.Style.STROKE);
        lines(canvas, DriveMap.RIVER, RIVER, 1.8f);
        for (int kind = 0; kind < DriveMap.ROAD_KINDS; kind++) {
            lines(canvas, kind, ROADS[kind], ROAD_WIDTHS[kind]);
        }
        lines(canvas, DriveMap.RAIL, RAIL, 0.9f);
    }

    private void lines(Canvas canvas, int kind, int color, float width) {
        paint.setColor(color);
        paint.setStrokeWidth(width * density);
        canvas.drawPath(view.path(map.lines.get(kind)), paint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(GROUND);
        if (ground != null) {
            canvas.drawBitmap(ground, 0, 0, null);
        }
        int from = chosen < 0 ? 0 : drive.songs.get(chosen).from;
        int to = chosen < 0 || chosen + 1 >= drive.songs.size() ? x.length - 1 : drive.songs.get(chosen + 1).from;
        paint.setStyle(Paint.Style.STROKE);
        glow(canvas, from, to);
        paint.setStrokeWidth(3.2f * density);
        for (int i = 1; i < x.length; i++) {
            float fast = drive.points.get(i).speed / Math.max(FAST_AT_LEAST, drive.fastest);
            paint.setColor(heat(fast));
            paint.setAlpha(i > from && i <= to ? 255 : 70);
            canvas.drawLine(x[i - 1], y[i - 1], x[i], y[i], paint);
        }
        paint.setAlpha(255);
        List<RectF> taken = new ArrayList<>();
        songs(canvas, taken);
        if (map != null) {
            names(canvas, taken);
        }
        if (panel > 0) {
            float start = getWidth() * (1 - panel);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(start - FADE_DP * density, 0, start, 0, Color.TRANSPARENT, GROUND, Shader.TileMode.CLAMP));
            canvas.drawRect(start - FADE_DP * density, 0, getWidth(), getHeight(), paint);
            paint.setShader(null);
        }
        legend(canvas);
    }

    /** The last place for letters */
    private float right() {
        return panel > 0 ? getWidth() * (1 - panel) - FADE_DP * density : getWidth();
    }

    private void glow(Canvas canvas, int from, int to) {
        Path path = new Path();
        path.moveTo(x[from], y[from]);
        for (int i = from + 1; i <= to; i++) {
            path.lineTo(x[i], y[i]);
        }
        paint.setMaskFilter(new BlurMaskFilter(11 * density, BlurMaskFilter.Blur.NORMAL));
        paint.setColor(Look.RED);
        paint.setAlpha(150);
        paint.setStrokeWidth(9 * density);
        canvas.drawPath(path, paint);
        paint.setMaskFilter(null);
    }

    private void songs(Canvas canvas, List<RectF> taken) {
        float right = right();
        float ring = 4.5f * density;
        for (int i = 0; i < drive.songs.size(); i++) {
            int at = drive.songs.get(i).from;
            taken.add(new RectF(x[at] - 2 * ring, y[at] - 2 * ring, x[at] + 2 * ring, y[at] + 2 * ring));
        }
        for (int i = 0; i < drive.songs.size(); i++) {
            int at = drive.songs.get(i).from;
            boolean shown = chosen < 0 || i == chosen;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(GROUND);
            canvas.drawCircle(x[at], y[at], ring, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * density);
            paint.setColor(shown ? Look.TEXT : PEAK);
            canvas.drawCircle(x[at], y[at], ring, paint);
            if (!shown) {
                continue;
            }
            paint.setTypeface(Look.semiBold(getContext()));
            paint.setTextSize(15 * density);
            String title = drive.songs.get(i).title;
            float width = paint.measureText(title);
            float left = x[at] + 11 * density;
            if (left + width > right) {
                left = Math.max(4 * density, x[at] - 11 * density - width);
            }
            RectF box = new RectF(left, y[at] - 10 * density, left + width, y[at] + 10 * density);
            box.inset(-2 * density, 0);
            boolean room = true;
            for (int j = 0; j < taken.size(); j++) {
                room &= j == i || !RectF.intersects(box, taken.get(j));
            }
            if (room || i == chosen) {
                taken.add(box);
                text(canvas, title, left, y[at] + 5 * density, Look.TEXT);
            }
        }
    }

    private void names(Canvas canvas, List<RectF> taken) {
        paint.setTypeface(Look.medium(getContext()));
        paint.setTextSize(12 * density);
        float right = right();
        for (DriveMap.Name name : map.names) {
            String text = (name.peak ? "▲ " : "") + name.text;
            float half = paint.measureText(text) / 2;
            float middle = view.x(name.longitude);
            float line = view.y(name.latitude);
            RectF box = new RectF(middle - half - 6 * density, line - 10 * density, middle + half + 6 * density, line + 10 * density);
            if (box.left < 0 || box.right > right || box.top < 0 || box.bottom > getHeight() - 44 * density) {
                continue;
            }
            boolean room = true;
            for (RectF other : taken) {
                room &= !RectF.intersects(box, other);
            }
            if (room) {
                taken.add(box);
                text(canvas, text, middle - half, line + 4 * density, name.peak ? PEAK : PLACE);
            }
        }
    }

    private void legend(Canvas canvas) {
        float left = 20 * density;
        float width = 130 * density;
        float top = getHeight() - 18 * density;
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(left, 0, left + width, 0, HEAT, HEAT_AT, Shader.TileMode.CLAMP));
        canvas.drawRect(left, top, left + width, top + 3 * density, paint);
        paint.setShader(null);
        paint.setTypeface(Look.medium(getContext()));
        paint.setTextSize(12 * density);
        String fast = getContext().getString(R.string.drive_fast);
        text(canvas, getContext().getString(R.string.drive_slow), left, top - 6 * density, Look.MUTED);
        text(canvas, fast, left + width - paint.measureText(fast), top - 6 * density, Look.MUTED);
        paint.setTextSize(10 * density);
        text(canvas, map != null ? "© OpenStreetMap contributors" : getContext().getString(
                asked ? R.string.drive_map_none : R.string.drive_map_loading), left + width + 16 * density, top + 3 * density, PEAK);
    }

    /** With a dark edge, to be readable on roads. */
    private void text(Canvas canvas, String text, float left, float base, int color) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3 * density);
        paint.setColor(GROUND);
        canvas.drawText(text, left, base, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawText(text, left, base, paint);
    }

    private static int heat(float part) {
        int i = 1;
        while (i < HEAT.length - 1 && part > HEAT_AT[i]) {
            i++;
        }
        float in = Math.max(0, Math.min(1, (part - HEAT_AT[i - 1]) / (HEAT_AT[i] - HEAT_AT[i - 1])));
        int a = HEAT[i - 1];
        int b = HEAT[i];
        return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * in),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * in),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * in));
    }
}
