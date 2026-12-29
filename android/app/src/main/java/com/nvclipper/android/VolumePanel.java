package com.nvclipper.android;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** One slider for everything and one for each app. Used inside NV Clipper and over the other apps. */
final class VolumePanel extends LinearLayout {
    VolumePanel(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundColor(0xF2060807);
        setPadding(dp(28), dp(18), dp(20), dp(18));
        setClickable(true);

        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        addRow(context.getString(R.string.volume_all), max, audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                value -> audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0));
        if (AppVolume.isPermitted(context)) {
            for (String name : MonitorApps.allowed(context)) {
                try {
                    PackageManager packages = context.getPackageManager();
                    addApp(String.valueOf(packages.getApplicationLabel(packages.getApplicationInfo(name, 0))), name);
                } catch (PackageManager.NameNotFoundException exc) {
                    // not installed
                }
            }
        }
        addApp(context.getString(R.string.volume_voice), AppVolume.VOICE);
        addApp(context.getString(R.string.volume_engine), AppVolume.ENGINE);
        if (!AppVolume.isPermitted(context)) {
            addView(Look.text(context, context.getString(R.string.volume_not_permitted), 16, Look.MUTED,
                    Look.medium(context)));
        }
    }

    private void addApp(String label, String key) {
        addRow(label, 100, AppVolume.get(getContext(), key), value -> AppVolume.set(getContext(), key, value));
    }

    private void addRow(String label, int max, int value, IntConsumer changed) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = Look.text(getContext(), label, 20, Look.TEXT, Look.medium(getContext()));
        name.setSingleLine();
        row.addView(name, new LayoutParams(dp(130), LayoutParams.WRAP_CONTENT));
        TextView number = Look.text(getContext(), String.valueOf(Math.round(value * 100f / max)), 22, Look.TEXT,
                Look.medium(getContext()));
        number.setGravity(Gravity.END);
        SeekBar bar = new SeekBar(getContext());
        bar.setMax(max);
        bar.setProgress(value);
        Look.style(bar);
        bar.setContentDescription(label);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar view, int progress, boolean fromUser) {
                number.setText(String.valueOf(Math.round(progress * 100f / max)));
                if (fromUser) {
                    changed.accept(progress);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar view) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar view) {
            }
        });
        row.addView(bar, new LayoutParams(0, dp(54), 1));
        row.addView(number, new LayoutParams(dp(46), LayoutParams.WRAP_CONTENT));
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
