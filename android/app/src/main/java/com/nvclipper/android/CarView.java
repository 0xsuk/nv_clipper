package com.nvclipper.android;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.IntConsumer;

/** The car of the chosen engine. Slide it for the next engine, tap it for sound on or off, double-tap it for the list. */
final class CarView extends View {
    private static final LruCache<String, Bitmap> CARS = new LruCache<>(30);

    private final Paint base = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint lit = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mask = new Paint();
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF place = new RectF();
    private final IntConsumer slide;
    private final Runnable twice;
    private boolean waiting;
    private final Runnable once = () -> {
        waiting = false;
        performClick();
    };
    private Bitmap car;
    private float downX;
    private boolean sliding;
    private VelocityTracker speed;

    /** slide gets +1 for the next car, -1 for the previous one, and is asked to call show(); twice is a double tap. */
    CarView(Context context, IntConsumer slide, Runnable twice) {
        super(context);
        this.slide = slide;
        this.twice = twice;
        mask.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        setLook(true, true);
    }

    /** The car's photo with its surroundings cut away, or null when there is none. */
    static Bitmap load(Context context, String id) {
        Bitmap found = CARS.get(id);
        if (found == null) {
            try (InputStream in = context.getAssets().open("look/cars/" + id + ".webp")) {
                found = BitmapFactory.decodeStream(in);
                CARS.put(id, found);
            } catch (IOException exc) {
                return null;
            }
        }
        return found;
    }

    void show(String id) {
        car = load(getContext(), id);
        place();
        invalidate();
    }

    void setLook(boolean dark, boolean on) {
        base.setColorFilter(dark ? Look.grade(on ? 0.75f : 0.3f, 1.25f, on ? 0.6f : 0.3f) : Look.grade(0.7f, 1.12f, on ? 0.95f : 0.5f));
        lit.setColorFilter(dark ? Look.grade(on ? 0.75f : 0.35f, 1.3f, on ? 1.1f : 0.5f) : Look.grade(0.7f, 1.15f, on ? 1.3f : 0.6f));
        invalidate();
    }

    private void place() {
        if (car == null || getWidth() == 0) {
            return;
        }
        float room = getHeight() * 0.94f;
        float scale = Math.min(getWidth() / (float) car.getWidth(), room / car.getHeight());
        float width = car.getWidth() * scale;
        float height = car.getHeight() * scale;
        float left = (getWidth() - width) / 2;
        place.set(left, room - height, left + width, room);
        // Light from the lamps above and behind reaches only the upper edges
        mask.setShader(new LinearGradient(0, place.top, width * 0.12f, place.bottom,
                new int[]{0xFF000000, 0x88000000, 0}, new float[]{0.04f, 0.22f, 0.5f}, Shader.TileMode.CLAMP));
        shadow.setShader(new RadialGradient(0, 0, 1, new int[]{0xF5000000, 0xD0000000, 0},
                new float[]{0, 0.6f, 1}, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        place();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (car == null) {
            return;
        }
        canvas.save();
        canvas.translate(place.centerX(), place.bottom - place.height() * 0.07f);
        canvas.scale(place.width() * 0.53f, place.height() * 0.15f);
        canvas.drawCircle(0, 0, 1, shadow);
        canvas.restore();
        canvas.drawBitmap(car, null, place, base);
        int layer = canvas.saveLayer(place, null);
        canvas.drawBitmap(car, null, place, lit);
        canvas.drawRect(place, mask);
        canvas.restoreToCount(layer);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animate().cancel();
                downX = event.getRawX();
                sliding = false;
                speed = VelocityTracker.obtain();
                break;
            case MotionEvent.ACTION_MOVE:
                float moved = event.getRawX() - downX;
                if (!sliding && Math.abs(moved) > ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                    sliding = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (sliding) {
                    setTranslationX(moved);
                    setAlpha(1 - Math.min(0.7f, Math.abs(moved) / getWidth()));
                }
                break;
            case MotionEvent.ACTION_UP:
                if (sliding) {
                    speed.computeCurrentVelocity(1000);
                    letGo(event.getRawX() - downX, speed.getXVelocity());
                } else {
                    settle();
                    removeCallbacks(once);
                    if (waiting) {
                        waiting = false;
                        twice.run();
                    } else {
                        waiting = true;
                        postDelayed(once, ViewConfiguration.getDoubleTapTimeout());
                    }
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                settle();
                break;
            default:
                break;
        }
        if (speed != null) {
            MotionEvent onScreen = MotionEvent.obtain(event);
            onScreen.setLocation(event.getRawX(), event.getRawY());      // the view itself moves with the finger
            speed.addMovement(onScreen);
            onScreen.recycle();
            if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                speed.recycle();
                speed = null;
            }
        }
        return true;
    }

    private void letGo(float moved, float velocity) {
        boolean far = Math.abs(moved) > getWidth() * 0.22f;
        boolean flung = Math.abs(velocity) > getWidth() * 1.2f && velocity * moved > 0;
        if (far || flung) {
            leave(moved < 0 ? 1 : -1);
        } else {
            settle();
        }
    }

    private void settle() {
        animate().translationX(0).alpha(1).setDuration(160).setListener(null);
    }

    /** This car drives out on one side and the next one comes in from the other. */
    void leave(int step) {
        float way = getWidth() * 0.9f * step;
        animate().translationX(-way).alpha(0).setDuration(150).setListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                animate().setListener(null);
                slide.accept(step);
                if (!cancelled) {
                    setTranslationX(way);
                }
                animate().translationX(0).alpha(1).setDuration(220);
            }
        });
    }
}
