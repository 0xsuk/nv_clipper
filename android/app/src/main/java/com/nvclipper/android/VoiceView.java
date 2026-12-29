package com.nvclipper.android;

import android.animation.ObjectAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.Layout;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * The talk with the assistant, over the lower part of whatever is shown: a red line of light that
 * moves with the voice, the user's words and the answer. Map and tachometer stay visible.
 * While it listens, all edges of the screen glow red: that is seen without looking.
 */
final class VoiceView extends ViewGroup {
    enum State { LISTENING, THINKING, TALKING, DONE }

    private final TextView heard;
    private final TextView answer;
    private final Light light;
    private final Edge edge;
    private final Paint shade = new Paint();
    private int below;

    VoiceView(Context context) {
        super(context);
        setWillNotDraw(false);
        heard = Look.text(context, "", 28, Look.MUTED_BRIGHT, Look.medium(context));
        heard.setMaxLines(2);
        addView(heard);
        answer = Look.text(context, "", 32, Look.TEXT, Look.semiBold(context));
        answer.setLineSpacing(0, 1.15f);
        addView(answer);
        edge = new Edge(context);
        addView(edge, 0);
        light = new Light(context);
        addView(light);
    }

    void setState(State state) {
        light.state = state;
        edge.lit = state == State.LISTENING;
        edge.invalidate();
        light.invalidate();
    }

    /** The loudness of the microphone, from MediaRecorder.getMaxAmplitude(). */
    void setLoudness(int amplitude, int quietest) {
        double above = 20 * Math.log10(Math.max(1, amplitude) / (double) Math.max(150, quietest));
        light.wanted = (float) Math.max(0, Math.min(1, above / 26));
        edge.wanted = light.wanted;
    }

    void showHeard(String text) {
        heard.setText(text);
        appear(heard);
    }

    void showAnswer(String text) {
        answer.setTextSize(text.length() > 80 ? 26 : 32);
        answer.scrollTo(0, 0);
        answer.setText(text);
        appear(answer);
    }

    /** Keeps the words being read in view when the answer is longer than the screen. */
    void follow(int position) {
        Layout lines = answer.getLayout();
        if (lines == null || position > answer.length()) {
            return;
        }
        int line = lines.getLineForOffset(position);
        int most = Math.max(0, lines.getHeight() - answer.getHeight());
        int wanted = Math.min(most, lines.getLineTop(Math.max(0, line - 1)));
        if (wanted != answer.getScrollY()) {
            ObjectAnimator.ofInt(answer, "scrollY", wanted).setDuration(300).start();
        }
    }

    private static void appear(View view) {
        view.setAlpha(0);
        view.setTranslationY(view.getResources().getDisplayMetrics().density * 10);
        view.animate().alpha(1).translationY(0).setDuration(220).start();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        below = insets.getSystemWindowInsetBottom();
        WindowManager windows = getContext().getSystemService(WindowManager.class);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                && getDisplay() != null && getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) {
            // The window may or may not reach behind our bar
            int rest = windows.getMaximumWindowMetrics().getBounds().bottom - windows.getCurrentWindowMetrics().getBounds().bottom;
            below = Math.max(below, dp(MonitorGuardService.BAR_DP) - rest);
        }
        requestLayout();
        return insets;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        int text = MeasureSpec.makeMeasureSpec(Math.min(width - 2 * dp(32), dp(1000)), MeasureSpec.EXACTLY);
        heard.measure(text, MeasureSpec.UNSPECIFIED);
        answer.measure(text, MeasureSpec.makeMeasureSpec(Math.round(height * 0.45f), MeasureSpec.AT_MOST));
        edge.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        light.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(96), MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int bottom = getHeight() - below;
        edge.layout(0, 0, getWidth(), bottom);
        light.layout(0, bottom - light.getMeasuredHeight(), getWidth(), bottom);
        int y = light.getTop() - (answer.length() == 0 ? 0 : answer.getMeasuredHeight());
        answer.layout(dp(32), y, dp(32) + answer.getMeasuredWidth(), y + answer.getMeasuredHeight());
        y -= heard.getMeasuredHeight() + dp(8);
        heard.layout(dp(32), y, dp(32) + heard.getMeasuredWidth(), y + heard.getMeasuredHeight());
        int top = Math.max(0, Math.min(y, bottom - dp(170)) - dp(110));
        shade.setShader(new LinearGradient(0, top, 0, bottom, new int[]{0, 0xC8000000, 0xF5000000},
                new float[]{0, 0.42f, 1}, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawRect(0, 0, getWidth(), getHeight(), shade);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** The glow around the screen; breathes slowly and gets stronger with the voice. */
    private static final class Edge extends View {
        private final Paint paint = new Paint();
        private boolean lit = false;
        private float wanted;
        private float strength;

        Edge(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float time = SystemClock.uptimeMillis() % 3600000 / 1000f;
            float aim = lit ? 0.62f + 0.08f * (float) Math.sin(time * 3) + 0.3f * wanted : 0;
            strength += (aim - strength) * 0.2f;
            if (!lit && strength < 0.01f) {
                strength = 0;
                return;
            }
            float width = getWidth();
            float height = getHeight();
            float reach = Math.min(width, height) * (0.11f + 0.07f * wanted);
            glow(canvas, 0, 0, reach, height, 0, 0, reach, 0);
            glow(canvas, width - reach, 0, width, height, width, 0, width - reach, 0);
            glow(canvas, 0, 0, width, reach, 0, 0, 0, reach);
            float line = 4 * getResources().getDisplayMetrics().density;
            paint.setShader(null);
            paint.setColor(Look.RED);
            paint.setAlpha(Math.round(255 * Math.min(1, strength * 1.3f)));
            canvas.drawRect(0, 0, line, height, paint);
            canvas.drawRect(width - line, 0, width, height, paint);
            canvas.drawRect(0, 0, width, line, paint);
            postInvalidateOnAnimation();
        }

        private void glow(Canvas canvas, float l, float t, float r, float b, float x0, float y0, float x1, float y1) {
            paint.setShader(new LinearGradient(x0, y0, x1, y1, new int[]{0xFFFF2A1F, 0x55FF2A1F, 0x00FF2A1F},
                    new float[]{0, 0.35f, 1}, Shader.TileMode.CLAMP));
            paint.setAlpha(Math.round(255 * strength * 0.75f));
            canvas.drawRect(l, t, r, b, paint);
        }
    }

    private static final class Light extends View {
        private static final int POINTS = 160;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float density = getResources().getDisplayMetrics().density;
        private State state = State.LISTENING;
        private float wanted;
        private float level;

        Light(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float time = SystemClock.uptimeMillis() % 3600000 / 1000f;
            float aim = state == State.LISTENING ? 0.22f + 0.78f * wanted
                    : state == State.TALKING ? 0.2f + 0.12f * (float) (Math.sin(time * 7.3) + Math.sin(time * 4.1)) : 0;
            level += (aim - level) * 0.18f;
            float width = getWidth();
            float middle = getHeight() * 0.5f;
            path.rewind();
            for (int i = 0; i <= POINTS; i++) {
                float x = i / (float) POINTS;
                double hill = Math.pow(Math.sin(Math.PI * x), 2.2);
                double wave = Math.sin(x * 23 - time * 7) * 0.5 + Math.sin(x * 41 + time * 9.5) * 0.3 + Math.sin(x * 67 - time * 13) * 0.2;
                float y = middle + (float) (wave * hill) * level * getHeight() * 0.62f;
                if (i == 0) {
                    path.moveTo(0, y);
                } else {
                    path.lineTo(x * width, y);
                }
            }
            if (state == State.THINKING) {
                float at = (float) (0.5 - 0.5 * Math.cos(time * 3.2)) * width;      // one light running to and fro
                float reach = width * 0.16f;
                stroke(canvas, new LinearGradient(at - reach, 0, at + reach, 0,
                        new int[]{0x30FF2A1F, 0xFFFF2A1F, 0x30FF2A1F}, null, Shader.TileMode.CLAMP));
            } else {
                stroke(canvas, new LinearGradient(0, 0, width, 0,
                        new int[]{0x20FF2A1F, 0xFFFF2A1F, 0xFFFF2A1F, 0x20FF2A1F}, new float[]{0, 0.3f, 0.7f, 1}, Shader.TileMode.CLAMP));
            }
            postInvalidateOnAnimation();
        }

        /** Wide and faint first, for the glow. */
        private void stroke(Canvas canvas, Shader color) {
            paint.setShader(color);
            int[] alphas = {22, 40, 255};
            float[] widths = {16, 8, 2.4f};
            for (int i = 0; i < widths.length; i++) {
                paint.setAlpha(alphas[i]);
                paint.setStrokeWidth(widths[i] * density);
                canvas.drawPath(path, paint);
            }
        }
    }
}
