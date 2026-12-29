package com.nvclipper.android;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Turns the external monitor into a car screen:
 * opens NV Clipper when the monitor appears, covers the system taskbar with a bar that only holds
 * the allowed apps, and brings NV Clipper back when any other app opens on the monitor.
 * The phone's own screen is never touched.
 */
public class MonitorGuardService extends AccessibilityService {
    private static final String TAG = "MonitorGuard";
    private static final int LAUNCH_ATTEMPTS = 6;
    private static final long LAUNCH_RETRY_MS = 1500;
    private static final long BAR_RETRY_MS = 500;
    private static final int BAR_DP = 56;      // same height as the system taskbar

    /** Dialogs, sign-in and system UI that allowed apps need. */
    private static final Set<String> SYSTEM_ALLOWED = new HashSet<>(Arrays.asList(
            "android",
            "com.android.systemui",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller"
    ));

    private final Handler handler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;
    private int monitorId = Display.INVALID_DISPLAY;
    private int attemptsLeft;
    private boolean clipperShown;
    private long lastKickMs;
    private WindowManager barWindowManager;
    private LinearLayout bar;

    private final Runnable launchTick = this::launchUntilShown;
    private final Runnable barTick = this::repairBar;
    private final SharedPreferences.OnSharedPreferenceChangeListener allowedListener = (prefs, key) -> {
        removeBar();
        addBar();
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
            refreshMonitor();
        }

        @Override
        public void onDisplayRemoved(int displayId) {
            // Do not search again here: a display that was just switched off can still be listed.
            if (displayId == monitorId) {
                setMonitor(Display.INVALID_DISPLAY);
            }
        }

        @Override
        public void onDisplayChanged(int displayId) {
            refreshMonitor();
        }
    };

    private final BroadcastReceiver unlockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (monitorId != Display.INVALID_DISPLAY && !clipperShown) {
                startLaunching(300);
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Log.w(TAG, "Android 13 or later is required");
            return;
        }
        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        displayManager.registerDisplayListener(displayListener, handler);
        registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED);
        MonitorApps.listen(this, allowedListener);
        refreshMonitor();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
            unregisterReceiver(unlockReceiver);
            MonitorApps.unlisten(this, allowedListener);
        }
        removeBar();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }

    private void refreshMonitor() {
        Display monitor = MonitorApps.findMonitor(this);
        int id = monitor == null ? Display.INVALID_DISPLAY : monitor.getDisplayId();
        if (id != monitorId) {
            setMonitor(id);
        }
    }

    private void setMonitor(int id) {
        Log.i(TAG, "monitor " + monitorId + " -> " + id);
        handler.removeCallbacks(launchTick);
        handler.removeCallbacks(barTick);
        removeBar();
        monitorId = id;
        clipperShown = false;
        if (id != Display.INVALID_DISPLAY) {
            handler.postDelayed(barTick, BAR_RETRY_MS);
            startLaunching(1000);
        }
    }

    // --- NV Clipper on the monitor ---

    private void startLaunching(long delayMs) {
        attemptsLeft = LAUNCH_ATTEMPTS;
        handler.removeCallbacks(launchTick);
        handler.postDelayed(launchTick, delayMs);
    }

    private void launchUntilShown() {
        // The first attempt always runs: a window event can also come from NV Clipper behind another app.
        boolean first = attemptsLeft == LAUNCH_ATTEMPTS;
        if ((clipperShown && !first) || monitorId == Display.INVALID_DISPLAY || attemptsLeft-- <= 0) {
            return;
        }
        if (first) {
            clipperShown = false;
        }
        launch(getPackageName());
        handler.postDelayed(launchTick, LAUNCH_RETRY_MS);
    }

    private void launch(String packageName) {
        Intent intent = packageName.equals(getPackageName())
                ? new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                : getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent == null || monitorId == Display.INVALID_DISPLAY) {
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(monitorId).toBundle());
        } catch (RuntimeException exc) {
            Log.w(TAG, "could not open " + packageName, exc);
        }
    }

    /** The system drops the bar with its display, even when the display returns under the same id. */
    private void repairBar() {
        handler.removeCallbacks(barTick);
        if (monitorId == Display.INVALID_DISPLAY || (bar != null && bar.isAttachedToWindow())) {
            return;
        }
        removeBar();
        addBar();
        if (bar == null) {      // the window token arrives a little after the display
            handler.postDelayed(barTick, BAR_RETRY_MS);
        }
    }

    private void openVoice() {
        if (monitorId == Display.INVALID_DISPLAY) {
            return;
        }
        startActivity(new Intent(this, VoiceActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(monitorId).toBundle());
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || event.getPackageName() == null
                || monitorId == Display.INVALID_DISPLAY
                || event.getDisplayId() != monitorId) {
            return;
        }
        repairBar();
        String name = event.getPackageName().toString();
        if (name.equals(getPackageName())) {
            if (MonitorApps.isActivity(this, name, event.getClassName())) {
                clipperShown = true;
            }
            return;
        }
        if (SYSTEM_ALLOWED.contains(name) || isKeyboard(name) || MonitorApps.allowed(this).contains(name)) {
            return;
        }
        // The launcher package also owns the taskbar, so only its real home screen counts.
        if (MonitorApps.isLauncher(this, name) && !MonitorApps.isActivity(this, name, event.getClassName())) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastKickMs < 400) {
            return;
        }
        lastKickMs = now;
        Log.i(TAG, "not allowed on the monitor: " + name + " " + event.getClassName());
        clipperShown = false;
        startLaunching(0);
    }

    private boolean isKeyboard(String packageName) {
        String ime = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        return ime != null && ime.startsWith(packageName + "/");
    }

    // --- the bar over the system taskbar ---

    private void addBar() {
        Display monitor = MonitorApps.findMonitor(this);
        if (bar != null || monitor == null || monitor.getDisplayId() != monitorId) {
            return;
        }
        Context context = createDisplayContext(monitor);
        barWindowManager = (WindowManager) context.getSystemService(WINDOW_SERVICE);
        bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER);
        bar.setBackgroundColor(Color.parseColor("#0F1115"));

        addText(context, "◀", "Back", v -> performGlobalAction(GLOBAL_ACTION_BACK));
        addApp(context, getPackageName());
        for (String name : MonitorApps.allowed(this)) {
            addApp(context, name);
        }
        addText(context, "🎤", "Voice", v -> openVoice());

        WindowManager.LayoutParams barParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                dp(context, BAR_DP),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        barParams.gravity = Gravity.BOTTOM;
        barParams.setTitle("NV Clipper bar");
        barParams.setFitInsetsTypes(0);
        try {
            barWindowManager.addView(bar, barParams);
        } catch (RuntimeException exc) {
            Log.w(TAG, "could not add the bar yet: " + exc.getMessage());
            bar = null;
        }
    }

    private void removeBar() {
        if (bar == null) {
            return;
        }
        try {
            barWindowManager.removeViewImmediate(bar);
        } catch (RuntimeException exc) {
            Log.w(TAG, "the bar was already gone", exc);
        }
        bar = null;
    }

    private void addApp(Context context, String packageName) {
        Drawable icon;
        CharSequence label;
        try {
            PackageManager pm = getPackageManager();
            icon = pm.getApplicationIcon(packageName);
            label = pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0));
        } catch (PackageManager.NameNotFoundException exc) {
            return;
        }
        ImageView view = new ImageView(context);
        view.setImageDrawable(icon);
        view.setContentDescription(label);
        int pad = dp(context, 6);
        view.setPadding(pad, pad, pad, pad);
        view.setOnClickListener(v -> launch(packageName));
        addItem(context, view);
    }

    private void addText(Context context, String symbol, String description, View.OnClickListener action) {
        TextView view = new TextView(context);
        view.setText(symbol);
        view.setTextColor(Color.WHITE);
        view.setTextSize(20);
        view.setGravity(Gravity.CENTER);
        view.setContentDescription(description);
        view.setOnClickListener(action);
        addItem(context, view);
    }

    private void addItem(Context context, View view) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.parseColor("#20242C"));
        background.setCornerRadius(dp(context, 12));
        view.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(context, 64), dp(context, 48));
        params.setMargins(dp(context, 8), 0, dp(context, 8), 0);
        bar.addView(view, params);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
