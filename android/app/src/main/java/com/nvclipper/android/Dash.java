package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.MotionEvent;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.style.ImageSpan;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;


/** The main screen: tachometer, clock and the car whose engine is heard. */
final class Dash extends ViewGroup {
    interface Host {
        void openVoice(String mode);

        void openEngines();

        void openSettings();

        void stepEngine(int step);

        void toggleEngine();

        void toggleTheme();

        /** True when the needle belongs to the car and can't be turned by hand. */
        boolean hasLiveRpm();

        /** The needle is held at this value; negative when it is let go. */
        void turnNeedle(float rpm);
    }

    final GaugeView gauge;
    final CarView car;
    final TextView clock;
    final TextView date;
    final TextView link;
    final TextView think;
    private String thinkShown;
    private Runnable oneTap;      // waits for a second one
    private boolean secondTap;
    private final TextView name;
    private final TextView detail;
    private final TextView position;
    private final ImageView theme;
    private final ImageView settings;
    private final CarPark park;
    private final Rect insets = new Rect();
    private boolean turning;
    private boolean engineOn;
    /** Beside another app: the tachometer takes all the room and the car only its empty quarter. */
    private boolean small;

    @SuppressLint("ClickableViewAccessibility")
    Dash(Context context, Host host) {
        super(context);
        setClipChildren(false);      // the car's shadow is wider than the car
        park = new CarPark(context);
        addView(park);
        gauge = new GaugeView(context);
        gauge.setContentDescription(context.getString(R.string.talk));
        View.OnTouchListener talk = HoldToTalk.attach(gauge, host::openVoice);
        gauge.setOnClickListener(v -> tapped(host));
        gauge.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                secondTap = oneTap != null;
                forgetTap();
                turning = !host.hasLiveRpm() && gauge.isOnScale(event.getX(), event.getY());
            }
            if (!turning) {
                return talk.onTouch(view, event);
            }
            boolean end = event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL;
            host.turnNeedle(end ? -1 : gauge.rpmAt(event.getX(), event.getY()));
            return true;
        });
        addView(gauge);
        car = new CarView(context, host::stepEngine, host::openEngines);
        car.setContentDescription(context.getString(R.string.engines));
        car.setOnClickListener(v -> host.toggleEngine());
        addView(car);
        clock = add("", Look.TEXT, Look.light(context));
        date = add("", Look.MUTED, Look.medium(context));
        name = add("", Look.TEXT, Typeface.create(Look.semiBold(context), Typeface.BOLD));
        name.setOnClickListener(v -> host.openEngines());
        detail = add("", Look.MUTED, Look.medium(context));
        position = add("", Look.MUTED, Look.medium(context));
        link = add("", Look.MUTED, Look.medium(context));
        link.setGravity(Gravity.CENTER_VERTICAL);
        link.setOnClickListener(v -> host.openSettings());
        think = add("", Look.MUTED, Look.medium(context));
        think.setGravity(Gravity.CENTER_VERTICAL);
        think.setPadding(dp(14), 0, dp(14), 0);
        think.setOnClickListener(v -> {
            MusicAssistant.nextEffort(context);
            showLink(link.getText().toString(), MusicAssistant.effort(context));
        });
        theme = icon(v -> host.toggleTheme());
        settings = icon(v -> host.openSettings());
        settings.setImageResource(R.drawable.ic_settings);
        settings.setContentDescription(context.getString(R.string.settings));
    }

    private ImageView icon(OnClickListener tap) {
        ImageView view = new ImageView(getContext());
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setOnClickListener(tap);
        addView(view);
        return view;
    }

    private TextView add(String value, int color, Typeface face) {
        TextView view = Look.text(getContext(), value, 20, color, face);
        view.setSingleLine();
        view.setIncludeFontPadding(false);
        addView(view);
        return view;
    }

    void setInsets(Rect value) {
        insets.set(value);
        requestLayout();
    }

    /** Leaves only the car park, as the background of the engine list. */
    void setEmpty(boolean empty) {
        for (int i = 0; i < getChildCount(); i++) {
            if (getChildAt(i) != park) {
                getChildAt(i).setVisibility(empty ? INVISIBLE : VISIBLE);
            }
        }
    }

    void setDark(boolean dark) {
        park.setDark(dark);
        gauge.setDark(dark);
        int ink = dark ? Look.TEXT : Look.INK;
        clock.setTextColor(ink);
        name.setTextColor(ink);
        theme.setColorFilter(ink);
        settings.setColorFilter(ink);
        theme.setImageResource(dark ? R.drawable.ic_sun : R.drawable.ic_moon);
        theme.setContentDescription(getContext().getString(dark ? R.string.to_light : R.string.to_dark));
        int quiet = dark ? Look.MUTED : Look.INK_MUTED;
        date.setTextColor(quiet);
        detail.setTextColor(quiet);
        position.setTextColor(quiet);
        link.setTextColor(quiet);
        think.setTextColor(quiet);
        clock.setTypeface(dark ? Look.light(getContext()) : Look.medium(getContext()));
    }

    void showEngine(EngineSound.Kind kind, int index, boolean on, boolean dark, String note) {
        name.setText(kind.name);
        detail.setText(note == null ? kind.detail : note);
        position.setText("‹   " + (index + 1) + " / " + EngineSound.KINDS.length + "   ›");
        engineOn = on;
        name.setAlpha(small ? 0 : on ? 1 : 0.55f);
        car.setLook(dark, on);
        car.show(kind.id);
    }

    /**
     * One tap talks, two go between the split screen and NV Clipper alone. Only the short tap has to wait for a
     * second one, and only with a monitor; holding the tachometer to talk starts as fast as ever.
     */
    private void tapped(Host host) {
        if (secondTap) {
            MonitorGuardService.toggleSplit();
        } else if (MonitorGuardService.canArrange()) {
            oneTap = () -> {
                oneTap = null;
                host.openVoice(VoiceActivity.MODE_TAP);
            };
            gauge.postDelayed(oneTap, ViewConfiguration.getDoubleTapTimeout());
        } else {
            host.openVoice(VoiceActivity.MODE_TAP);
        }
    }

    private void forgetTap() {
        gauge.removeCallbacks(oneTap);
        oneTap = null;
    }

    /** The car's connection, and how much the assistant thinks behind a small lamp. */
    void showLink(String can, String effort) {
        link.setText(can);
        String shown = effort + think.getCurrentTextColor() + think.getTextSize();
        if (shown.equals(thinkShown)) {
            return;
        }
        thinkShown = shown;
        Drawable lamp = getContext().getDrawable(R.drawable.ic_think).mutate();
        int side = Math.round(think.getTextSize() * 1.15f);
        lamp.setBounds(0, 0, side, side);
        lamp.setTint(think.getCurrentTextColor());
        SpannableString line = new SpannableString("  " + effort);
        line.setSpan(new ImageSpan(lamp, ImageSpan.ALIGN_CENTER), 0, 1, 0);
        think.setText(line);
        think.setContentDescription("考える量 " + effort);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        exactly(park, width, height);
        int w = width - insets.left - insets.right;
        int h = height - insets.top - insets.bottom;
        exactly(theme, dp(56), dp(56));
        exactly(settings, dp(56), dp(56));
        boolean wide = w > h;
        small = w < h * 1.5f && h < w * 1.6f;
        for (TextView view : new TextView[]{date, name, detail, position}) {
            view.setAlpha(small ? 0 : view == name && !engineOn ? 0.55f : 1);
            view.setClickable(!small && view == name);
        }
        if (small) {
            measureSmall(w, h);
            return;
        }
        float unit = wide ? Math.min(h, w * 0.6f) : Math.min(w, h * 0.52f);
        size(clock, unit * (wide ? 0.125f : 0.15f));
        size(date, unit * (wide ? 0.026f : 0.04f));
        size(name, unit * (wide ? 0.06f : 0.075f));
        size(detail, unit * (wide ? 0.034f : 0.044f));
        size(position, unit * (wide ? 0.03f : 0.042f));
        size(link, unit * (wide ? 0.028f : 0.04f));
        size(think, unit * (wide ? 0.028f : 0.04f));
        int gaugeSide = Math.round(wide ? Math.min(h * 0.96f, w * 0.5f) : Math.min(w * 0.94f, h * 0.5f));
        exactly(gauge, gaugeSide, gaugeSide);
        exactly(car, Math.round(wide ? w * 0.46f : w * 0.94f), Math.round(wide ? h * 0.5f : h * 0.29f));
        for (TextView view : new TextView[]{clock, date, name, detail, position}) {
            view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
        }
        link.measure(MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY));
        think.measure(MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY));
    }

    private void measureSmall(int w, int h) {
        int side = Math.min(w, h);
        exactly(gauge, side, side);
        exactly(car, Math.round(side * 0.42f), Math.round(side * 0.27f));
        size(clock, side * 0.075f);
        size(link, side * 0.03f);
        size(think, side * 0.03f);
        for (TextView view : new TextView[]{clock, date, name, detail, position}) {
            view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
        }
        link.measure(MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(36), MeasureSpec.EXACTLY));
        think.measure(MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(36), MeasureSpec.EXACTLY));
    }

    private static void size(TextView view, float pixels) {
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, pixels);
    }

    private static void exactly(View view, int width, int height) {
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        at(park, 0, 0);
        int left = insets.left;
        int top = insets.top;
        int right = getWidth() - insets.right;
        int bottom = getHeight() - insets.bottom;
        int w = right - left;
        int h = bottom - top;
        int edge = Math.round(Math.min(w, h) * 0.045f);
        if (small) {
            int side = gauge.getMeasuredWidth();
            int gaugeLeft = left + (w - side) / 2;
            int gaugeTop = bottom - side - (h - side) / 2;
            at(gauge, gaugeLeft, gaugeTop);
            at(car, Math.min(right - car.getMeasuredWidth() - edge / 3, gaugeLeft + Math.round(side * 0.57f)),
                    gaugeTop + Math.round(side * 0.71f));
            at(clock, left + edge / 2, top + edge / 3);
            at(theme, right - theme.getMeasuredWidth(), top);
            at(settings, theme.getLeft() - settings.getMeasuredWidth(), theme.getTop());
            at(link, left + edge / 2, bottom - link.getMeasuredHeight());
            at(think, link.getRight(), link.getTop());
            return;
        }
        if (w > h) {
            at(gauge, left + edge / 2, top + (h - gauge.getMeasuredHeight()) / 2 + edge / 2);
            at(clock, right - edge - clock.getMeasuredWidth(), top + edge / 2);
            at(theme, clock.getLeft() - theme.getMeasuredWidth() - edge / 2,
                    clock.getTop() + (clock.getMeasuredHeight() - theme.getMeasuredHeight()) / 2);
            at(settings, theme.getLeft() - settings.getMeasuredWidth(), theme.getTop());
            at(date, right - edge - date.getMeasuredWidth(), clock.getBottom() + edge / 6);
            at(name, right - edge - name.getMeasuredWidth(), date.getBottom() + edge);
            at(detail, right - edge - detail.getMeasuredWidth(), name.getBottom() + edge / 5);
            at(position, right - edge - (car.getMeasuredWidth() + position.getMeasuredWidth()) / 2,
                    bottom - edge / 2 - position.getMeasuredHeight());
            at(car, right - edge / 2 - car.getMeasuredWidth(), position.getTop() - edge / 4 - car.getMeasuredHeight());
        } else {
            at(clock, left + edge, top + edge);
            at(theme, right - edge / 2 - theme.getMeasuredWidth(), top + edge / 2);
            at(settings, theme.getLeft() - settings.getMeasuredWidth(), theme.getTop());
            at(date, right - edge - date.getMeasuredWidth(), clock.getBottom() - date.getMeasuredHeight());
            at(gauge, left + (w - gauge.getMeasuredWidth()) / 2, clock.getBottom() + edge);
            at(position, left + (w - position.getMeasuredWidth()) / 2,
                    bottom - link.getMeasuredHeight() - position.getMeasuredHeight() - edge / 2);
            at(car, left + (w - car.getMeasuredWidth()) / 2, position.getTop() - car.getMeasuredHeight());
            int textTop = gauge.getTop() + Math.round(gauge.getMeasuredHeight() * 0.88f);
            at(name, right - edge - name.getMeasuredWidth(), textTop);
            at(detail, right - edge - detail.getMeasuredWidth(), name.getBottom() + edge / 5);
        }
        at(link, left + edge, bottom - link.getMeasuredHeight() - edge / 6);
        at(think, link.getRight(), link.getTop());
    }

    private static void at(View view, int left, int top) {
        view.layout(left, top, left + view.getMeasuredWidth(), top + view.getMeasuredHeight());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
