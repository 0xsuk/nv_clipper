package com.nvclipper.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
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

        void openSettings();

        void onListClosed();
    }

    private final Host host;
    private final boolean dark;
    private final List<View> cells = new ArrayList<>();
    private final TextView off;
    private VolumePanel volume;

    EngineList(Context context, Host host, boolean dark, boolean landscape) {
        super(context);
        this.host = host;
        this.dark = dark;
        setBackgroundColor(dark ? 0xB0000000 : 0x80000000);
        setClickable(true);

        LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(landscape ? 32 : 18), dp(10), dp(landscape ? 32 : 18), 0);
        addView(page, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(context);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Look.text(context, context.getString(R.string.engines), landscape ? 36 : 28, Look.TEXT,
                Typeface.create(Look.semiBold(context), Typeface.BOLD)),
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        action(top, R.string.volume, v -> toggleVolume());
        action(top, R.string.settings, v -> host.openSettings());
        off = action(top, R.string.engine_off, v -> host.onEngineChosen(EngineSound.isOn() ? null : EngineSound.shown(context)));
        action(top, R.string.close_mark, v -> close()).setContentDescription(context.getString(R.string.engine_close));
        page.addView(top, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(64)));

        ScrollView scroll = new ScrollView(context);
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
        off.setText(selected == null ? R.string.on : R.string.engine_off);      // what a tap does
        off.setTextColor(selected == null ? Look.RED : Look.MUTED_BRIGHT);
    }

    void close() {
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
        TextView view = Look.text(getContext(), getContext().getString(name), 20, Look.MUTED_BRIGHT,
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
        TextView name = Look.text(getContext(), kind.name, 20, Look.TEXT,
                Typeface.create(Look.semiBold(getContext()), Typeface.BOLD));
        name.setSingleLine();
        cell.addView(name, bottom(34, LayoutParams.WRAP_CONTENT));
        TextView detail = Look.text(getContext(), kind.detail, 16, dark ? Look.MUTED : Look.MUTED_BRIGHT,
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
