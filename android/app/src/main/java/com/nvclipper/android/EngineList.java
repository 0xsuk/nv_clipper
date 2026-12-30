package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * All engines at once. It covers the main screen instead of being one of its own, because leaving
 * MainActivity would drop the CAN connection.
 */
final class EngineList extends FrameLayout {
    interface Host {
        /** null turns the sound off. */
        void onEngineChosen(EngineSound.Kind kind);

        void onListClosed();
    }

    private final Host host;
    private final boolean dark;
    private final List<View> cells = new ArrayList<>();
    private final TextView power;
    private final ScrollView scroll;
    private VolumePanel volume;
    private float downX;
    private float downY;
    private boolean pulling;
    private VelocityTracker speed;

    EngineList(Context context, Host host, boolean dark, boolean landscape) {
        super(context);
        this.host = host;
        this.dark = dark;
        setBackgroundColor(dark ? 0xB0000000 : 0x66E9EBE8);
        setClickable(true);

        LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(landscape ? 32 : 18), dp(10), dp(landscape ? 32 : 18), 0);
        addView(page, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(context);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Look.text(context, context.getString(R.string.engines), landscape ? 36 : 28, (dark ? Look.TEXT : Look.INK),
                Typeface.create(Look.semiBold(context), Typeface.BOLD));
        title.setMaxLines(1);
        title.setAutoSizeTextTypeUniformWithConfiguration(12, landscape ? 36 : 28, 1, TypedValue.COMPLEX_UNIT_SP);
        title.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(title, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        action(top, R.string.volume, v -> toggleVolume());
        power = action(top, R.string.engine_is_off, v -> host.onEngineChosen(EngineSound.isOn() ? null : EngineSound.shown(context)));
        action(top, R.string.close_mark, v -> close()).setContentDescription(context.getString(R.string.engine_close));
        page.addView(top, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(64)));

        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        page.addView(scroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        // Beside another app there is less room than on the whole monitor
        int columns = Math.max(2, Math.min(5, getResources().getConfiguration().screenWidthDp / 200));
        LinearLayout row = null;
        for (int i = 0; i < EngineSound.KINDS.length; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(context);
                rows.addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(landscape ? 228 : 196)));
            }
            View cell = cell(EngineSound.KINDS[i]);
            cells.add(cell);
            row.addView(cell, cellParams());
        }
        for (int i = EngineSound.KINDS.length; i % columns != 0; i++) {
            row.addView(new View(context), cellParams());
        }
        render();
    }

    /** Called by MainActivity whenever the chosen engine changes. */
    void render() {
        EngineSound.Kind selected = EngineSound.selected();
        for (int i = 0; i < cells.size(); i++) {
            boolean chosen = EngineSound.KINDS[i] == selected;
            ViewGroup cell = (ViewGroup) cells.get(i);
            ((ImageView) cell.getChildAt(0)).setColorFilter(chosen ? Look.grade(0.8f, 1.15f, 1.1f)
                    : dark ? Look.grade(0.65f, 1.2f, 0.65f) : Look.grade(0.7f, 1.1f, 0.85f));
            cell.getChildAt(3).setVisibility(chosen ? VISIBLE : INVISIBLE);
        }
        power.setText(selected == null ? R.string.engine_is_off : R.string.engine_is_on);      // the state, as on the home screen
        power.setTextColor(selected != null ? Look.RED : dark ? Look.MUTED : Look.INK_MUTED);
    }

    // --- pulled down from the top of the list, it closes ---

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = event.getRawX();
            downY = event.getRawY();
            pulling = false;
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && isPull(event)) {
            startPull();
        }
        return pulling;
    }

    private boolean isPull(MotionEvent event) {
        float down = event.getRawY() - downY;
        return volume == null && scroll.getScrollY() == 0
                && down > ViewConfiguration.get(getContext()).getScaledTouchSlop()
                && down > Math.abs(event.getRawX() - downX) * 1.5f;
    }

    private void startPull() {
        pulling = true;
        speed = VelocityTracker.obtain();
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean up = event.getActionMasked() == MotionEvent.ACTION_UP;
        if (!pulling && event.getActionMasked() == MotionEvent.ACTION_MOVE && isPull(event)) {
            startPull();      // began beside the pictures
        }
        if (!pulling) {
            return true;
        }
        float down = Math.max(0, event.getRawY() - downY);
        MotionEvent onScreen = MotionEvent.obtain(event);
        onScreen.setLocation(event.getRawX(), event.getRawY());      // the view itself moves with the finger
        speed.addMovement(onScreen);
        onScreen.recycle();
        if (!up && event.getActionMasked() != MotionEvent.ACTION_CANCEL) {
            setTranslationY(down);
            return true;
        }
        speed.computeCurrentVelocity(1000);
        boolean leave = up && (down > getHeight() * 0.22f || down > dp(24) && speed.getYVelocity() > dp(700));
        speed.recycle();
        speed = null;
        pulling = false;
        if (leave) {
            animate().translationY(getHeight()).setDuration(180).withEndAction(this::close).start();
        } else {
            animate().translationY(0).setDuration(180).start();
        }
        return true;
    }

    void close() {
        if (getParent() == null) {
            return;      // the cross was tapped while it was already leaving
        }
        ((ViewGroup) getParent()).removeView(this);
        host.onListClosed();
    }

    private void toggleVolume() {
        if (volume != null) {
            removeView(volume);
            volume = null;
            return;
        }
        volume = new VolumePanel(getContext());
        LayoutParams params = new LayoutParams(Math.min(dp(520), getWidth() - dp(20)), LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        params.setMargins(0, dp(76), dp(10), 0);
        addView(volume, params);
    }

    private TextView action(LinearLayout parent, int name, OnClickListener action) {
        TextView view = Look.text(getContext(), getContext().getString(name), 20, dark ? Look.MUTED_BRIGHT : Look.INK,
                Look.medium(getContext()));
        view.setGravity(Gravity.CENTER);
        view.setMinWidth(dp(56));
        view.setPadding(dp(14), 0, dp(14), 0);
        view.setOnClickListener(action);
        parent.addView(view, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        return view;
    }

    private View cell(EngineSound.Kind kind) {
        FrameLayout cell = new FrameLayout(getContext());
        ImageView car = new ImageView(getContext());
        Bitmap photo = CarView.load(getContext(), kind.id);
        car.setImageBitmap(photo);
        car.setScaleType(ImageView.ScaleType.FIT_END);
        LayoutParams carParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        carParams.bottomMargin = dp(70);
        cell.addView(car, carParams);
        TextView name = Look.text(getContext(), kind.name, 20, (dark ? Look.TEXT : Look.INK),
                Typeface.create(Look.semiBold(getContext()), Typeface.BOLD));
        name.setSingleLine();
        cell.addView(name, bottom(34, LayoutParams.WRAP_CONTENT));
        TextView detail = Look.text(getContext(), kind.detail, 16, dark ? Look.MUTED : Look.INK_MUTED,
                Look.medium(getContext()));
        detail.setSingleLine();
        cell.addView(detail, bottom(14, LayoutParams.WRAP_CONTENT));
        View line = new View(getContext());
        line.setBackgroundColor(Look.RED);
        cell.addView(line, bottom(5, dp(3)));
        cell.setContentDescription(kind.name);
        cell.setOnClickListener(v -> {
            if (EngineSound.selected() == kind) {
                close();
            } else {
                host.onEngineChosen(kind);
            }
        });
        return cell;
    }

    private LayoutParams bottom(int margin, int height) {
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, height, Gravity.BOTTOM);
        params.bottomMargin = dp(margin);
        return params;
    }

    private LinearLayout.LayoutParams cellParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1);
        params.setMargins(dp(8), 0, dp(8), 0);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
