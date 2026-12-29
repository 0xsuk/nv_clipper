package com.nvclipper.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.widget.SeekBar;
import android.widget.TextView;

/** Colours, letters and controls of the car park look. The light mode is the same place with the lamps on. */
final class Look {
    static final int TEXT = Color.parseColor("#E9ECEA");
    static final int MUTED = Color.parseColor("#9AA19D");
    static final int MUTED_BRIGHT = Color.parseColor("#DDE3E0");
    /** Text and lines on the light background */
    static final int INK = Color.parseColor("#0B0D0C");
    static final int INK_MUTED = Color.parseColor("#343A37");
    static final int LINE = Color.parseColor("#2B302D");
    static final int RED = Color.parseColor("#FF2A1F");
    static final int DEEP_RED = Color.parseColor("#D3201A");

    private static Typeface light;
    private static Typeface medium;
    private static Typeface semiBold;

    private Look() {
    }

    static Typeface light(Context context) {
        return light == null ? light = font(context, "Light") : light;
    }

    static Typeface medium(Context context) {
        return medium == null ? medium = font(context, "Medium") : medium;
    }

    static Typeface semiBold(Context context) {
        return semiBold == null ? semiBold = font(context, "SemiBold") : semiBold;
    }

    private static Typeface font(Context context, String weight) {
        return Typeface.createFromAsset(context.getAssets(), "fonts/BarlowCondensed-" + weight + ".ttf");
    }

    static TextView text(Context context, String value, float sp, int color, Typeface face) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(face);
        return view;
    }

    /** Turns a daylight photo into one taken down here. */
    static ColorMatrixColorFilter grade(float saturation, float contrast, float brightness) {
        ColorMatrix matrix = new ColorMatrix();
        matrix.setSaturation(saturation);
        float scale = contrast * brightness;
        float shift = 127.5f * (1 - contrast) * brightness;
        matrix.postConcat(new ColorMatrix(new float[]{
                scale, 0, 0, 0, shift,
                0, scale, 0, 0, shift,
                0, 0, scale, 0, shift,
                0, 0, 0, 1, 0}));
        return new ColorMatrixColorFilter(matrix);
    }

    static void style(SeekBar bar) {
        float density = bar.getResources().getDisplayMetrics().density;
        GradientDrawable knob = new GradientDrawable();
        knob.setShape(GradientDrawable.OVAL);
        knob.setColor(TEXT);
        int size = Math.round(24 * density);
        knob.setSize(size, size);
        bar.setThumb(knob);
        bar.setThumbOffset(size / 2);
        bar.setPadding(size, 0, size, 0);
        bar.setSplitTrack(false);
        bar.setBackground(null);
        bar.setProgressTintList(ColorStateList.valueOf(TEXT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#6A716D")));
        bar.setMinHeight(Math.round(3 * density));
        bar.setMaxHeight(Math.round(3 * density));
    }
}
