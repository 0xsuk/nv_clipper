package com.nvclipper.android;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.view.WindowMetrics;
import android.view.WindowInsets;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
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

import java.util.Collections;
import java.util.List;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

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
    static final int BAR_DP = 56;      // same height as the system taskbar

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
    private SpeakerGuard speaker;
    private int attemptsLeft;
    private boolean clipperShown;      // or whatever else belongs on the left
    private static MonitorGuardService running;
    private static MonitorLayout layout;
    private static MonitorLayout lastSplit;
    private WindowMover mover;
    private long lastKickMs;
    private WindowManager barWindowManager;
    private LinearLayout bar;
    private VolumePanel volume;
    private SpeedLight speedLight;
    private WindowManager speedWindows;
    private ImageView talk;
    private final Map<String, View> items = new LinkedHashMap<>();
    private String front = "";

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
        AppVolume.start(this);
        speaker = new SpeakerGuard(this, handler);
        running = this;
        mover = new WindowMover(this, name -> launch(name, monitorId));
        refreshMonitor();
    }

    @Override
    public void onDestroy() {
        SpeedLight.end();
        running = null;
        handler.removeCallbacksAndMessages(null);
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
            unregisterReceiver(unlockReceiver);
            MonitorApps.unlisten(this, allowedListener);
            WakeListener.stop(this);
            mover.close();
            speaker.close();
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
        layout = MonitorLayout.single(getPackageName());
        SpeedLight.end();
        if (id == Display.INVALID_DISPLAY) {
            WakeListener.stop(this);
            DriveLogService.stop(this);
        } else {
            WakeListener.start(this, this, () -> openVoice(VoiceActivity.MODE_WAKE));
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
        launchAll();
        handler.postDelayed(launchTick, LAUNCH_RETRY_MS);
    }

    /** True when there is a monitor to arrange. */
    static boolean canArrange() {
        return running != null && running.monitorId != Display.INVALID_DISPLAY;
    }

    static void arrange(MonitorLayout wanted) {
        if (canArrange()) {
            // Remembered when it is left, in whichever way
            if (layout.panes.size() == 2 && layout.has(running.getPackageName()) && !layout.onPhone.contains(running.getPackageName())) {
                lastSplit = layout;
            }
            layout = wanted;
            running.clipperShown = false;
            running.startLaunching(0);
            running.markFront(wanted.panes.get(0));
        }
    }

    /** Between NV Clipper alone and the last split screen it was part of. */
    static void toggleSplit() {
        if (!canArrange()) {
            return;
        }
        String clipper = running.getPackageName();
        if (layout.panes.size() == 2) {
            arrange(MonitorLayout.single(clipper));
            return;
        }
        boolean usable = lastSplit != null;
        for (String name : usable ? lastSplit.panes : Collections.<String>emptyList()) {
            usable &= name.equals(clipper) || MonitorApps.allowed(running).contains(name);
        }
        arrange(usable ? lastSplit : MonitorLayout.single(clipper).with(running, NavListener.MAPS, "右"));
    }

    /** What the monitor shows, from left to right; empty without a monitor. */
    static List<String> panes() {
        return canArrange() ? layout.panes : Collections.emptyList();
    }

    static String describeLayout(Context context) {
        return canArrange() ? "今のモニターの並び: " + layout.describe(context) + "。\n"
                : "今モニターはつながっていない。使えるのはスマホの画面だけなので、アプリを出す頼みは layout で target を 名前@スマホ にする。\n";
    }

    /** Why nothing can be pressed on the phone's screen just now, or null. */
    static String whyNotPress(Context context) {
        return running == null ? "ユーザー補助で NV Clipper をオンにしてください"
                : running.getSystemService(KeyguardManager.class).isKeyguardLocked() ? "スマホのロックを外してからもう一度言ってください" : null;
    }

    static void switchBluetooth(boolean on) {
        if (running != null) {
            new PhoneSettings(running).switchBluetooth(on);
        }
    }

    static void connectBluetooth(String name) {
        if (running != null) {
            new PhoneSettings(running).connectBluetooth(name);
        }
    }

    static void stopApp(Context context, String packageName) {
        if (packageName.equals(context.getPackageName()) && EngineSound.isOn()) {
            MainActivity.chooseEngine(context, null);
        }
        end(context, packageName, stopped -> {
            if (stopped && canArrange() && layout.has(packageName)) {
                MonitorLayout rest = layout.without(packageName);
                if (rest != null) {
                    arrange(rest);
                } else if (!packageName.equals(context.getPackageName())) {
                    arrange(MonitorLayout.single(context.getPackageName()));
                }
            }
        });
    }

    /** Ends the app and opens it where it was, or on the phone. */
    static void restartApp(Context context, String packageName, boolean onPhone) {
        end(context, packageName, stopped -> {
            if (!canArrange()) {
                openOnPhone(context, packageName);
            } else if (onPhone && !layout.onPhone.contains(packageName)) {
                MonitorLayout rest = layout.without(packageName);
                arrange((rest != null ? rest : MonitorLayout.single(
                        packageName.equals(context.getPackageName()) ? NavListener.MAPS : context.getPackageName()))
                        .withPhone(packageName));
            } else {
                arrange(layout.has(packageName) ? layout : MonitorLayout.single(packageName));
            }
        });
    }

    private static void end(Context context, String packageName, Consumer<Boolean> then) {
        if (packageName.equals(context.getPackageName())) {      // stopping its process would switch off this service
            MainActivity.close();
            new Handler(Looper.getMainLooper()).postDelayed(() -> then.accept(true), 700);
        } else if (running != null) {
            new PhoneSettings(running).stop(packageName, then);
        }
    }

    static void openOnPhone(Context context, String packageName) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent != null) {
            (running != null ? running : context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    optionsFor(packageName, Display.DEFAULT_DISPLAY));
        }
    }

    static boolean keepsOnPhone(String packageName) {
        return canArrange() && layout.onPhone.contains(packageName);
    }

    /** For opening a song: in its own half if it has one, and never under the others. */
    static Bundle optionsFor(String packageName, int displayId) {
        ActivityOptions options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId);
        if (canArrange() && displayId == running.monitorId) {
            options.setLaunchBounds(layout.place(packageName, running.freeArea()));
            // ActivityOptions has no public setter for this. If the system ignores it, WindowMover leaves the window alone.
            Bundle bundle = options.toBundle();
            bundle.putInt("android.activity.windowingMode",
                    layout.isFullScreen(running, packageName) ? 1 : 5);      // WINDOWING_MODE_FULLSCREEN, _FREEFORM
            return bundle;
        }
        Bundle bundle = options.toBundle();
        if (displayId == Display.DEFAULT_DISPLAY) {      // a window from the monitor would keep its size on the phone
            bundle.putInt("android.activity.windowingMode", 1);      // WINDOWING_MODE_FULLSCREEN
        }
        return bundle;
    }

    /** The side for music that is only to be heard: its app has to open, but what was there comes back in front of it. */
    static final String HIDDEN = "出さない";

    /** Before opening an app; side is the place named in the same request, or empty. */
    static void prepareSide(String packageName, String side) {
        if (canArrange() && side.equals(HIDDEN)) {
            MonitorLayout rest = layout.without(packageName);
            layout = rest != null ? rest : MonitorLayout.single(running.getPackageName());
        } else if (canArrange()) {
            layout = side.isEmpty() ? layout.beside(running, packageName) : layout.with(running, packageName, side);
        }
    }

    /** A song or a map was opened: everything goes to the place that prepareSide gave it. */
    static void afterSong() {
        if (!canArrange()) {
            return;
        }
        MonitorLayout before = layout;
        boolean split = before.panes.size() == 2;
        running.handler.postDelayed(() -> {
            if (canArrange() && layout == before) {
                arrange(before);
            }
        }, split ? 3000 : 1500);
    }

    private void launchAll() {
        for (String name : layout.onPhone) {
            launch(name, Display.DEFAULT_DISPLAY);
        }
        mover.arrange(layout, monitorId, freeArea());
    }

    /** The monitor without the status bar and our own bar. */
    private Rect freeArea() {
        // A plain display context would answer with the phone's own screen
        Context context = createWindowContext(displayManager.getDisplay(monitorId),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
        WindowMetrics metrics = context.getSystemService(WindowManager.class).getMaximumWindowMetrics();
        Rect area = new Rect(metrics.getBounds());
        area.top += metrics.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        area.bottom -= dp(context, BAR_DP);
        Log.i(TAG, "free area " + area.toShortString());
        return area;
    }

    private void launch(String packageName, int displayId) {
        Intent intent = packageName.equals(getPackageName())
                ? new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                : getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent == null || monitorId == Display.INVALID_DISPLAY) {
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(intent, optionsFor(packageName, displayId));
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

    private void openVoice(String mode) {
        if (monitorId == Display.INVALID_DISPLAY) {
            return;
        }
        startActivity(VoiceActivity.intent(this, mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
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
                clipperShown |= name.equals(layout.panes.get(0));
                if (!VoiceActivity.class.getName().contentEquals(event.getClassName())) {
                    markFront(name);
                }
            }
            return;
        }
        if (SYSTEM_ALLOWED.contains(name) || isKeyboard(name) || MonitorApps.allowed(this).contains(name)) {
            clipperShown |= name.equals(layout.panes.get(0));
            if (items.containsKey(name)) {
                markFront(name);
            }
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
        bar.setBackgroundColor(Color.BLACK);
        items.clear();

        addIcon(context, R.drawable.ic_back, "Back", v -> goBack());
        addApp(context, getPackageName());
        for (String name : MonitorApps.allowed(this)) {
            addApp(context, name);
        }
        addIcon(context, R.drawable.ic_volume, getString(R.string.volume), v -> toggleVolume());
        addVoice(context);
        markFront(front);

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
        closeVolume();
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
        View view = symbol(context, packageName.equals(getPackageName()) ? getDrawable(R.drawable.ic_gauge) : plain(icon),
                label, v -> {
                    closeVolume();
                    arrange(MonitorLayout.single(packageName));
                });
        items.put(packageName, view);
    }

    /** The app's one-coloured icon where it has one, so that the bar stays quiet. */
    private static Drawable plain(Drawable icon) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && icon instanceof AdaptiveIconDrawable) {
            Drawable single = ((AdaptiveIconDrawable) icon).getMonochrome();
            if (single != null) {
                // Adaptive icons keep a wide empty border
                return new InsetDrawable(single.mutate(), -0.32f);
            }
        }
        return icon;
    }

    private void addIcon(Context context, int drawable, String description, View.OnClickListener action) {
        symbol(context, getDrawable(drawable), description, action);
    }

    private View symbol(Context context, Drawable icon, CharSequence description, View.OnClickListener action) {
        boolean ownColours = icon instanceof AdaptiveIconDrawable;
        ImageView view = new ImageView(context);
        view.setImageDrawable(icon);
        if (!ownColours) {
            view.setColorFilter(Look.TEXT);
        }
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setContentDescription(description);
        view.setOnClickListener(action);
        int side = dp(context, 26);
        int top = dp(context, 14);
        view.setPadding(side, top, side, top);
        bar.addView(view, new LinearLayout.LayoutParams(dp(context, 80), LinearLayout.LayoutParams.MATCH_PARENT));
        return view;
    }

    /** A red line over the app that is in front, or over both halves. */
    private void markFront(String packageName) {
        front = packageName;
        for (Map.Entry<String, View> item : items.entrySet()) {
            boolean here = layout.panes.contains(packageName) ? layout.panes.contains(item.getKey())
                    : item.getKey().equals(packageName);
            LayerDrawable line = new LayerDrawable(new Drawable[]{new ColorDrawable(here ? Look.RED : Color.TRANSPARENT)});
            line.setLayerGravity(0, Gravity.TOP | Gravity.FILL_HORIZONTAL);
            line.setLayerHeight(0, dp(item.getValue().getContext(), 3));
            item.getValue().setBackground(line);
        }
    }

    private void goBack() {
        if (volume != null) {
            closeVolume();
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
    }

    private void toggleVolume() {
        if (volume != null) {
            closeVolume();
            return;
        }
        Context context = bar.getContext();
        VolumePanel panel = new VolumePanel(context);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                dp(context, 540), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.START;
        params.y = dp(context, BAR_DP);
        params.setTitle("NV Clipper volume");
        params.setFitInsetsTypes(0);
        panel.setOnTouchListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                handler.postDelayed(this::closeVolume, 150);      // after a tap on the bar's own button
            }
            return false;
        });
        try {
            barWindowManager.addView(panel, params);
            volume = panel;
        } catch (RuntimeException exc) {
            Log.w(TAG, "could not show the volumes", exc);
        }
    }

    private void closeVolume() {
        if (volume != null) {
            try {
                barWindowManager.removeViewImmediate(volume);
            } catch (RuntimeException exc) {
                Log.w(TAG, "the volumes were already gone", exc);
            }
            volume = null;
        }
    }

    /** Lies over every app and lets all touches through. On the main thread. */
    static void showSpeedLight(boolean on) {
        if (running == null) {
            return;
        }
        MonitorGuardService me = running;
        if (me.speedLight != null) {
            try {
                me.speedWindows.removeViewImmediate(me.speedLight);
            } catch (RuntimeException exc) {
                Log.w(TAG, "the speed light was already gone", exc);
            }
            me.speedLight = null;
        }
        if (!on || me.monitorId == Display.INVALID_DISPLAY) {
            return;
        }
        Context context = me.createWindowContext(me.displayManager.getDisplay(me.monitorId),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
        Rect area = me.freeArea();
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(area.width(), area.bottom,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.setFitInsetsTypes(0);
        params.setTitle("NV Clipper speed light");
        me.speedWindows = context.getSystemService(WindowManager.class);
        me.speedLight = new SpeedLight(context);
        try {
            me.speedWindows.addView(me.speedLight, params);
        } catch (RuntimeException exc) {
            Log.w(TAG, "could not show the speed light", exc);
            me.speedLight = null;
        }
    }

    /** The assistant's screen lies over the others and must not bring the system's bar back. */
    static boolean isClipperAlone() {
        return canArrange() && layout.isFullScreen(running, running.getPackageName());
    }

    /** The talk button is lit while the microphone records a request. On the main thread. */
    static void showListening(boolean on) {
        if (running != null && running.talk != null) {
            running.talk.setBackgroundColor(on ? Look.DEEP_RED : 0);
        }
    }

    /** Everything beside the icons is one talk button, easy to hit without looking. */
    private void addVoice(Context context) {
        ImageView view = new ImageView(context);
        view.setImageDrawable(getDrawable(R.drawable.ic_mic));
        view.setColorFilter(Look.TEXT);
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setContentDescription(getString(R.string.talk));
        HoldToTalk.attach(view, this::openVoice);
        talk = view;
        View edge = new View(context);
        edge.setBackgroundColor(Look.LINE);
        bar.addView(edge, new LinearLayout.LayoutParams(dp(context, 1), LinearLayout.LayoutParams.MATCH_PARENT));
        bar.addView(view, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
