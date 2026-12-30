package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Shows in the corner of the eye that the car drifts away from the speed the driver chose:
 * the bottom edge glows when it gets slower, the top edge when it gets faster.
 */
@SuppressLint("ViewConstructor")
final class SpeedLight extends View {
    private static final int FASTEST_KMH = 180;         // anything above is not a speed
    private static final int FRESH_MS = 3000;
    private static final float SHOWN_FROM = 3;          // km/h away from the chosen speed
    private static final float HIDDEN_BELOW = 2;        // less, so that it doesn't flicker at the border
    private static final float FULL_AT = 10;
    private static final float ROLLING_FROM = 10;        // at a red light nobody has to be told to go faster
    private static final int SLOWER = 0x3D8BFF;
    private static final int FASTER = 0xFFB020;

    private static volatile double carSpeed;
    private static volatile long carAt = -FRESH_MS;
    private static volatile long canAt = -FRESH_MS;
    private static volatile int wanted;                 // km/h, 0 when off
    private static volatile double speedWhenAsked = Double.NaN;

    private final Paint paint = new Paint();
    private float shown;                                // -1 slower to 1 faster
    private boolean lit;

    SpeedLight(Context context) {
        super(context);
    }

    // --- the car ---

    /** From CAN: exact, ten times a second, and as high as the car's own meter shows it (3 to 4 % above the GPS). */
    static void onCarSpeed(double kmh) {
        canAt = SystemClock.elapsedRealtime();
        onSpeed(kmh);
    }

    /** From the GPS, about a second late: only while the car itself is silent. */
    static void onGpsSpeed(double kmh) {
        if (SystemClock.elapsedRealtime() - canAt >= FRESH_MS) {
            onSpeed(kmh);
        }
    }

    private static void onSpeed(double kmh) {
        if (kmh <= FASTEST_KMH) {
            carSpeed = kmh;
            carAt = SystemClock.elapsedRealtime();
        }
    }

    /** km/h, or NaN while it isn't known. */
    static double now(Context context) {
        double typed = typed(context);
        return !Double.isNaN(typed) ? typed : SystemClock.elapsedRealtime() - carAt < FRESH_MS ? carSpeed : Double.NaN;
    }

    /** Test aid: a speed left in the private cache folder (adb run-as), in debug builds only. */
    private static double typed(Context context) {
        if ((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return Double.NaN;
        }
        File file = new File(context.getCacheDir(), "speed.txt");
        try {
            return file.exists() ? Double.parseDouble(
                    new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim()) : Double.NaN;
        } catch (IOException | NumberFormatException exc) {
            return Double.NaN;
        }
    }

    // --- the order ---

    /** The driver starts to speak: 「この速度で」 means the speed at this moment. */
    static void remember(Context context) {
        speedWhenAsked = now(context);
    }

    /** kmh 0 means the speed at which the driver began to speak. Returns what to say. */
    static String keep(Context context, int kmh) {
        if (kmh == 0 && Double.isNaN(speedWhenAsked)) {
            return "車の速度がまだ読めないので、合わせられません";
        }
        int speed = kmh == 0 ? (int) Math.round(speedWhenAsked) : kmh;
        if (speed < 10 || speed > FASTEST_KMH) {
            return "その速度には合わせられません";
        }
        wanted = speed;
        Log.i("SpeedLight", "keep " + speed + ", now " + now(context));
        MonitorGuardService.showSpeedLight(true);
        return "時速" + speed + "キロに合わせます" + (Double.isNaN(now(context)) ? "。今は車の速度が読めません" : "");
    }

    static void end() {
        wanted = 0;
        MonitorGuardService.showSpeedLight(false);
    }

    // --- the light ---

    @Override
    protected void onDraw(Canvas canvas) {
        postInvalidateDelayed(50);
        double speed = now(getContext());
        float away = wanted == 0 || Double.isNaN(speed) || speed < ROLLING_FROM ? 0 : (float) (speed - wanted);
        lit = Math.abs(away) >= (lit ? HIDDEN_BELOW : SHOWN_FROM);
        // At the border already bright enough to be noticed
        float aim = lit ? Math.signum(away) * Math.min(1, 0.4f + 0.6f * (Math.abs(away) - HIDDEN_BELOW) / (FULL_AT - HIDDEN_BELOW)) : 0;
        shown += (aim - shown) * 0.15f;
        float strength = Math.abs(shown);
        if (strength < 0.02f) {
            return;
        }
        boolean faster = shown > 0;
        int color = faster ? FASTER : SLOWER;
        float height = getHeight();
        float reach = height * (0.08f + 0.16f * strength);
        float edge = faster ? 0 : height;
        float inner = faster ? reach : height - reach;
        paint.setShader(new LinearGradient(0, edge, 0, inner, new int[]{0xFF000000 | color, 0x66000000 | color, color},
                new float[]{0, 0.3f, 1}, Shader.TileMode.CLAMP));
        paint.setAlpha(Math.round(255 * Math.min(1, 0.35f + 0.65f * strength)));
        canvas.drawRect(0, Math.min(edge, inner), getWidth(), Math.max(edge, inner), paint);
    }
}
