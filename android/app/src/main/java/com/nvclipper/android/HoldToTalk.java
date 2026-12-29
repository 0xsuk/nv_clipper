package com.nvclipper.android;

import android.annotation.SuppressLint;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.function.Consumer;

/**
 * Makes a view a big talk button: hold it to speak and let go to send. A short tap also opens the
 * microphone, which then waits for a pause in the speech.
 */
final class HoldToTalk implements View.OnTouchListener {
    /** Long enough to tell a hold from a scroll or a brush of the hand */
    private static final int HOLD_MS = 180;

    private final Consumer<String> open;
    private float x;
    private float y;
    private boolean held;
    private View view;
    private final Runnable hold = this::startHold;

    /** open shows VoiceActivity with the given mode. */
    @SuppressLint("ClickableViewAccessibility")
    static View.OnTouchListener attach(View view, Consumer<String> open) {
        HoldToTalk listener = new HoldToTalk(open);
        view.setOnTouchListener(listener);
        view.setOnClickListener(v -> open.accept(VoiceActivity.MODE_TAP));
        return listener;
    }

    private HoldToTalk(Consumer<String> open) {
        this.open = open;
    }

    private void startHold() {
        held = true;
        view.getParent().requestDisallowInterceptTouchEvent(true);
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        open.accept(VoiceActivity.MODE_HOLD);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouch(View touched, MotionEvent event) {
        view = touched;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                x = event.getX();
                y = event.getY();
                held = false;
                view.setPressed(true);
                view.setAlpha(0.7f);
                view.postDelayed(hold, HOLD_MS);
                break;
            case MotionEvent.ACTION_MOVE:
                int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop() * 2;
                if (!held && Math.hypot(event.getX() - x, event.getY() - y) > slop) {
                    end();
                }
                break;
            case MotionEvent.ACTION_UP:
                boolean tap = !held && view.isPressed();
                boolean release = held;
                end();
                if (release) {
                    VoiceActivity.released();
                } else if (tap) {
                    view.performClick();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                boolean cut = held;
                end();
                if (cut) {
                    VoiceActivity.released();
                }
                break;
            default:
                break;
        }
        return true;
    }

    private void end() {
        view.removeCallbacks(hold);
        view.setPressed(false);
        view.setAlpha(1f);
        held = false;
    }
}
