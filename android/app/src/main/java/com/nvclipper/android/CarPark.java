package com.nvclipper.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import java.io.IOException;
import java.io.InputStream;

/** The place behind everything: a photo of an underground car park, darkened (or veiled in white) where the text stands. */
final class CarPark extends View {
    private final Paint photo = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint side = new Paint();
    private final Paint ends = new Paint();
    private final RectF target = new RectF();
    private Bitmap bitmap;
    private boolean dark = true;

    CarPark(Context context) {
        super(context);
        try (InputStream in = context.getAssets().open("look/park.webp")) {
            bitmap = BitmapFactory.decodeStream(in);
        } catch (IOException exc) {
            setBackgroundColor(Color.BLACK);
        }
        setDark(true);
    }

    void setDark(boolean value) {
        dark = value;
        photo.setColorFilter(dark ? Look.grade(0.45f, 1.15f, 0.62f) : Look.grade(0.55f, 0.95f, 2.1f));
        shade();
        invalidate();
    }

    private void shade() {
        int width = getWidth();
        int height = getHeight();
        if (width == 0) {
            return;
        }
        boolean wide = width > height;
        float[] stops = {0, 0.42f, 0.68f};
        side.setShader(new LinearGradient(0, 0, wide ? width : 0, wide ? 0 : height,
                dark ? new int[]{0xD9000000, 0x99000000, wide ? 0 : 0x55000000}
                        : new int[]{0xE0E9EBE8, 0xCCE9EBE8, wide ? 0x73E9EBE8 : 0xB3E9EBE8}, stops, Shader.TileMode.CLAMP));
        ends.setShader(new LinearGradient(0, 0, 0, height,
                dark ? new int[]{0xAA000000, 0, 0, 0xDD000000} : new int[]{0x99E9EBE8, 0x00E9EBE8, 0x00E9EBE8, 0x80E9EBE8},
                new float[]{0, 0.32f, 0.66f, 0.94f}, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        shade();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bitmap == null) {
            return;
        }
        float scale = Math.max(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
        float width = bitmap.getWidth() * scale;
        float height = bitmap.getHeight() * scale;
        float left = (getWidth() - width) / 2;
        float top = (getHeight() - height) / 2 - (getWidth() > getHeight() ? 0 : getHeight() * 0.02f);
        target.set(left, top, left + width, Math.max(getHeight(), top + height));
        canvas.drawBitmap(bitmap, null, target, photo);
        canvas.drawRect(0, 0, getWidth(), getHeight(), side);
        canvas.drawRect(0, 0, getWidth(), getHeight(), ends);
    }
}
