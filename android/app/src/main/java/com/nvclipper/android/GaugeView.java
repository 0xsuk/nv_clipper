package com.nvclipper.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

import java.util.Locale;

public class GaugeView extends View {
    private static final float MAX_RPM = 8000f;
    private static final float START_DEG = -116f;
    private static final float SWEEP_DEG = 268f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float rpm;
    private boolean dark;
    private int text = Color.parseColor("#050505");
    private int muted = Color.parseColor("#72747B");
    private int card = Color.WHITE;
    private int border = Color.parseColor("#E1E3E7");
    private int red = Color.parseColor("#FF2A1F");

    public GaugeView(Context context) {
        super(context);
    }

    public void setRpm(float rpm) {
        this.rpm = Math.max(0f, Math.min(MAX_RPM, rpm));
        invalidate();
    }

    public void setTheme(boolean dark, int text, int muted, int card, int border, int red) {
        this.dark = dark;
        this.text = text;
        this.muted = muted;
        this.card = card;
        this.border = border;
        this.red = red;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f + dp(16);
        float radius = Math.min(w, h) * 0.42f;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(card);
        canvas.drawCircle(cx, cy, radius + dp(28), paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setColor(border);
        canvas.drawCircle(cx, cy, radius + dp(28), paint);

        RectF arcRect = new RectF(cx - radius, cy - radius, cx + radius, cy + radius);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(dp(4));
        paint.setColor(red);
        canvas.drawArc(arcRect, START_DEG + SWEEP_DEG * 0.875f - 90f, SWEEP_DEG * 0.125f, false, paint);

        for (int i = 0; i <= 80; i++) {
            int tickRpm = i * 100;
            float deg = START_DEG + tickRpm / MAX_RPM * SWEEP_DEG;
            boolean major = tickRpm % 1000 == 0;
            boolean mid = tickRpm % 500 == 0;
            boolean hot = tickRpm >= 7000;
            float inner = radius - (major ? dp(36) : mid ? dp(25) : dp(15));
            float outer = radius + (hot ? dp(7) : 0);
            float[] p1 = polar(cx, cy, inner, deg);
            float[] p2 = polar(cx, cy, outer, deg);
            paint.setStrokeWidth(major ? dp(3) : dp(1));
            paint.setColor(hot ? red : major ? text : muted);
            canvas.drawLine(p1[0], p1[1], p2[0], p2[1], paint);

            if (major) {
                float[] label = polar(cx, cy, radius - dp(65), deg);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(dp(22));
                paint.setColor(hot ? red : text);
                canvas.drawText(String.format(Locale.US, "%d", tickRpm / 1000), label[0], label[1] + dp(8), paint);
                paint.setStyle(Paint.Style.STROKE);
            }
        }

        float needleDeg = START_DEG + rpm / MAX_RPM * SWEEP_DEG;
        canvas.save();
        canvas.rotate(needleDeg, cx, cy);
        Path needle = new Path();
        needle.moveTo(cx, cy - radius + dp(28));
        needle.lineTo(cx - dp(8), cy - dp(4));
        needle.lineTo(cx, cy + dp(12));
        needle.lineTo(cx + dp(8), cy - dp(4));
        needle.close();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(dark ? Color.parseColor("#F2F3F5") : Color.parseColor("#202124"));
        canvas.drawPath(needle, paint);
        canvas.restore();

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(dark ? Color.parseColor("#F2F3F5") : Color.parseColor("#202124"));
        canvas.drawCircle(cx, cy, dp(18), paint);
        paint.setColor(dark ? Color.parseColor("#111317") : Color.WHITE);
        canvas.drawCircle(cx, cy, dp(7), paint);
    }

    private float[] polar(float cx, float cy, float radius, float deg) {
        double angle = Math.toRadians(deg - 90f);
        return new float[]{
                (float) (cx + radius * Math.cos(angle)),
                (float) (cy + radius * Math.sin(angle))
        };
    }

    private float dp(int value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
