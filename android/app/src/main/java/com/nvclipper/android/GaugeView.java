package com.nvclipper.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** A tachometer of thin lines around one big number, drawn straight onto the background. */
public class GaugeView extends View {
    static final float MAX_RPM = 7000f;
    private static final float RED_FROM = EngineSound.CAR_REDLINE;
    private static final float START_DEG = 135f;      // clockwise from three o'clock
    private static final float SWEEP_DEG = 225f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arc = new RectF();
    private float rpm;
    private boolean dark = true;

    public GaugeView(Context context) {
        super(context);
    }

    void setDark(boolean value) {
        dark = value;
        invalidate();
    }

    public void setRpm(float value) {
        float next = Math.max(0f, Math.min(MAX_RPM, value));
        if (next != rpm) {
            rpm = next;
            invalidate();
        }
    }

    private float side() {
        return Math.min(getWidth(), getHeight());
    }

    /** True for the scale and the needle, false for the middle with the number. */
    boolean isOnScale(float x, float y) {
        float distance = (float) Math.hypot(x - side() / 2, y - side() / 2) / side();
        return distance > 0.34f && distance < 0.56f && sweepAt(x, y) >= -12 && sweepAt(x, y) <= SWEEP_DEG + 12;
    }

    float rpmAt(float x, float y) {
        return Math.max(0, Math.min(1, sweepAt(x, y) / SWEEP_DEG)) * MAX_RPM;
    }

    private float sweepAt(float x, float y) {
        double angle = Math.toDegrees(Math.atan2(y - side() / 2, x - side() / 2)) - START_DEG;
        while (angle < -(360 - SWEEP_DEG) / 2) {
            angle += 360;
        }
        return (float) angle;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float side = side();
        float center = side / 2;
        int ink = dark ? Look.TEXT : Look.INK;
        float weight = dark ? 1 : 1.5f;      // thin dark lines drown in daylight
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        for (int i = 0; i * 50 <= MAX_RPM; i++) {
            float value = i * 50;
            boolean major = i % 20 == 0;
            boolean middle = i % 10 == 0;
            paint.setColor(value >= RED_FROM ? Look.DEEP_RED : ink);
            paint.setAlpha(major ? 255 : dark ? 150 : 215);
            paint.setStrokeWidth(side * weight * (major ? 0.005f : 0.0023f));
            line(canvas, value, 0.47f, 0.47f - (major ? 0.046f : middle ? 0.026f : 0.013f));
            if (major) {
                paint.setStyle(Paint.Style.FILL);
                paint.setTypeface(dark ? Look.medium(getContext()) : Look.semiBold(getContext()));
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(side * (dark ? 0.054f : 0.06f));
                double angle = angle(value);
                canvas.drawText(String.valueOf(i / 20), center + (float) Math.cos(angle) * side * 0.386f,
                        center + (float) Math.sin(angle) * side * 0.386f + side * 0.019f, paint);
                paint.setStyle(Paint.Style.STROKE);
            }
        }
        float radius = side * 0.484f;
        arc.set(center - radius, center - radius, center + radius, center + radius);
        paint.setColor(Look.DEEP_RED);
        paint.setStrokeWidth(side * weight * 0.005f);
        canvas.drawArc(arc, START_DEG + SWEEP_DEG * RED_FROM / MAX_RPM, SWEEP_DEG * (1 - RED_FROM / MAX_RPM), false, paint);

        paint.setColor(dark ? Look.RED : Look.DEEP_RED);
        paint.setStrokeWidth(side * weight * 0.0075f);
        line(canvas, rpm, 0.48f, 0.235f);

        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setColor(ink);
        paint.setTypeface(Look.semiBold(getContext()));
        paint.setTextSize(side * 0.29f);
        canvas.drawText(String.valueOf(Math.round(rpm / 10) * 10), center, side * 0.625f, paint);
        paint.setColor(dark ? Look.MUTED_BRIGHT : Look.INK_MUTED);
        paint.setAlpha(dark ? 190 : 255);
        paint.setTypeface(Look.medium(getContext()));
        paint.setTextSize(side * 0.032f);
        paint.setLetterSpacing(0.25f);
        canvas.drawText("RPM", center, side * 0.69f, paint);
        paint.setLetterSpacing(0);
    }

    private static double angle(float value) {
        return Math.toRadians(START_DEG + SWEEP_DEG * value / MAX_RPM);
    }

    private void line(Canvas canvas, float value, float from, float to) {
        float side = side();
        float cos = (float) Math.cos(angle(value)) * side;
        float sin = (float) Math.sin(angle(value)) * side;
        canvas.drawLine(side / 2 + cos * from, side / 2 + sin * from, side / 2 + cos * to, side / 2 + sin * to, paint);
    }
}
