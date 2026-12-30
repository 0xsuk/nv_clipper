package com.nvclipper.android;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import java.util.Arrays;
import android.view.ViewGroup;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "com.nvclipper.android.USB_PERMISSION";
    private static final String TAG = "NvClipper";
    private static final int HAND_IDLE_MS = 5000;
    private static final int GREETING_RPM = 4300;
    private static final int GREETING_MS = 550;
    private static final int SERIAL_BAUD = 115200;
    private static final int SLCAN_BITRATE_CODE = 6;
    /** The adapter to reconnect after the activity moves to another display while the engine sound is on */
    private static String carriedDevice;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<DeviceEntry> entries = new ArrayList<>();
    private final LinkedHashMap<String, String> frames = new LinkedHashMap<>();

    private UsbManager usbManager;
    private DeviceEntry selectedEntry;
    private UsbDeviceConnection usbConnection;
    private UsbSerialPort serialPort;
    private Thread readerThread;
    private volatile boolean reading;
    private volatile int connectionGeneration;
    private static WeakReference<MainActivity> onScreen;
    private boolean uiActive;
    private boolean reconnectOnStart;
    private String reconnectDeviceName;
    private boolean renderScheduled;
    private boolean dark = true;
    private final android.graphics.Rect panelInsets = new android.graphics.Rect();

    private FrameLayout shell;
    private Dash dash;
    private EngineList engineList;
    /** Connection, sound and screen settings; the list of USB adapters lives here */
    private ScrollView settings;
    private LinearLayout deviceList;
    private Button permissionButton;
    private Button connectButton;
    private Button themeButton;
    private Button stretchButton;
    private Button creditButton;
    private Button delayButton;
    private TextView soundText;
    private TextView statusText;
    private TextView framesText;
    private TextView usbDetailText;

    /** Without the car the needle can be turned by hand, and a new engine revs up once by itself. */
    private float handRpm;
    private float handTarget = -1;
    private long handUntil;
    private static boolean greetEngine;      // the assistant chooses engines too
    private boolean handActive;

    private double rpm;
    private String source;
    private String raw;
    private boolean seen;
    private long updatedAtMs;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (device != null) {
                    setStatus(granted ? "USB permission granted." : "USB permission denied.");
                    selectByDeviceName(device.getDeviceName());
                }
                renderUsbState();
                if (granted) {
                    connectByItself();
                }
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                setStatus("USB device attached.");
                scanUsb();
                connectByItself();
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                disconnectSerial(false);
                askedForUsb = null;
                setStatus("USB device detached.");
                scanUsb();
            }
        }
    };

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateClock();
            mainHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable freshnessTicker = new Runnable() {
        @Override
        public void run() {
            renderVehicleState();
            mainHandler.postDelayed(this, 250);
        }
    };

    /** A hub needs a moment, and the adapter may fail at first or fall silent when the ignition is turned. */
    private final Runnable canKeeper = new Runnable() {
        @Override
        public void run() {
            mainHandler.postDelayed(this, 2000);
            if (onScreen == null || onScreen.get() != MainActivity.this || !uiActive && !EngineSound.isOn() && !MonitorGuardService.canArrange()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (serialPort == null) {
                if (!stayDisconnected && !UsbSerialProber.getDefaultProber().findAllDrivers(usbManager).isEmpty()) {
                    scanUsb();
                    connectByItself();
                }
            } else if (now - lastLineMs > SILENT_MS) {
                lastLineMs = now;
                UsbSerialPort port = serialPort;
                Log.i("CanLink", "silent, opening the channel again");
                new Thread(() -> {
                    try {
                        setupSlcan(port);
                    } catch (IOException | RuntimeException exc) {
                        Log.w("CanLink", "no answer", exc);
                        mainHandler.post(() -> {
                            if (serialPort == port) {
                                disconnectSerial(false);
                            }
                        });
                    }
                }, "slcan-setup").start();
            }
        }
    };
    private static final int SILENT_MS = 6000;
    private volatile long lastLineMs;

    private static boolean askedForPlace;
    private static boolean stayDisconnected;
    private static String askedForUsb;

    private final SharedPreferences.OnSharedPreferenceChangeListener themeListener = (prefs, key) -> {
        dark = prefs.getBoolean("dark", true);
        if (engineList != null && engineList.getParent() != null) {
            engineList.close();
        }
        applyTheme();
    };

    private static SharedPreferences looks(Context context) {
        return context.getSharedPreferences("MainActivity", MODE_PRIVATE);
    }

    /** Also by voice, while this screen may be behind another app. */
    static void setDark(Context context, boolean dark) {
        looks(context).edit().putBoolean("dark", dark).apply();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (carriedDevice != null) {
            reconnectOnStart = true;
            reconnectDeviceName = carriedDevice;
            carriedDevice = null;
        }
        configureWindow();
        dark = looks(this).getBoolean("dark", true);
        looks(this).registerOnSharedPreferenceChangeListener(themeListener);
        EngineSound.restore(this);
        AppVolume.start(this);
        buildUi();
        registerUsbReceiver();
        scanUsb();
        mainHandler.postDelayed(canKeeper, 2000);
        returnToMonitor(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        returnToMonitor(intent);
    }

    /** Plugging in USB opens the app on the phone. If the monitor is there, go back to it. */
    private void returnToMonitor(Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                || intent == null || !UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            return;
        }
        Display monitor = MonitorApps.findMonitor(this);
        Display current = getDisplay();
        if (MonitorGuardService.keepsOnPhone(getPackageName()) || monitor == null || current == null || current.getDisplayId() == monitor.getDisplayId()) {
            return;
        }
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(monitor.getDisplayId()).toBundle());
    }

    @Override
    protected void onStart() {
        super.onStart();
        uiActive = true;
        onScreen = new WeakReference<>(this);
        EngineSoundService.update(this);
        EngineSound.listen(this::showEngine);
        showEngine();
        // With the monitor connected, MonitorGuardService listens instead
        if (getWindowManager().getDefaultDisplay().getDisplayId() == Display.DEFAULT_DISPLAY) {
            WakeListener.start(this, this, () -> startActivity(VoiceActivity.intent(this, VoiceActivity.MODE_WAKE)));
        }
        startUiTickers();
        scanUsb();
        if (reconnectOnStart) {
            setStatus("Reconnecting CAN adapter...");
            mainHandler.postDelayed(this::tryReconnectAfterResume, 300);
        } else {
            connectByItself();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanUsb();
        if (Places.isPermitted(this)) {
            if (MonitorGuardService.canArrange()) {
                DriveLogService.start(this);      // allowed only while this screen is visible
            }
        } else if (!askedForPlace) {
            askedForPlace = true;
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION}, 7);
        }
    }

    @Override
    protected void onStop() {
        uiActive = false;
        WakeListener.stop(this);
        EngineSound.listen(null);
        // With the monitor, the engine sound and the speed light can be asked for while Maps is in front
        if (serialPort != null && !EngineSound.isOn() && !MonitorGuardService.canArrange()) {
            reconnectOnStart = true;
            reconnectDeviceName = selectedEntry == null ? null : selectedEntry.device.getDeviceName();
            disconnectSerial(true);
        }
        stopUiTickers();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (serialPort != null && EngineSound.isOn() && selectedEntry != null) {
            carriedDevice = selectedEntry.device.getDeviceName();
        } else if (isChangingConfigurations() && reconnectOnStart) {
            carriedDevice = reconnectDeviceName;
        }
        mainHandler.removeCallbacksAndMessages(null);
        looks(this).unregisterOnSharedPreferenceChangeListener(themeListener);
        unregisterReceiver(usbReceiver);
        disconnectSerial(true);
        super.onDestroy();
    }

    private void startUiTickers() {
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.removeCallbacks(freshnessTicker);
        mainHandler.removeCallbacks(handTicker);
        clockTicker.run();
        freshnessTicker.run();
        handTicker.run();
    }

    private void stopUiTickers() {
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.removeCallbacks(freshnessTicker);
        mainHandler.removeCallbacks(handTicker);
        handActive = false;
        handTarget = -1;
        renderScheduled = false;
    }

    /** Plugging the adapter in is enough; only "Disconnect" in the settings keeps it off. */
    private void connectByItself() {
        if (serialPort != null || stayDisconnected || selectedEntry == null || selectedEntry.driver == null) {
            return;
        }
        if (usbManager.hasPermission(selectedEntry.device)) {
            connectSerial();
        } else if (!selectedEntry.device.getDeviceName().equals(askedForUsb)) {
            askedForUsb = selectedEntry.device.getDeviceName();
            requestSelectedPermission();
        }
    }

    private void tryReconnectAfterResume() {
        if (!uiActive || !reconnectOnStart || serialPort != null) {
            return;
        }
        if (reconnectDeviceName != null) {
            for (DeviceEntry entry : entries) {
                if (entry.device.getDeviceName().equals(reconnectDeviceName)) {
                    selectedEntry = entry;
                    break;
                }
            }
        }
        if (selectedEntry != null && selectedEntry.driver != null && usbManager.hasPermission(selectedEntry.device)) {
            reconnectOnStart = false;
            connectSerial();
        } else {
            setStatus("Reconnect waiting: USB adapter or permission is not ready.");
            renderUsbState();
        }
    }

    private void configureWindow() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        }
    }

    private void registerUsbReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
    }

    private void buildUi() {
        shell = new FrameLayout(this);
        shell.setBackgroundColor(Color.BLACK);
        dash = new Dash(this, new Dash.Host() {
            @Override
            public void openVoice(String mode) {
                startActivity(VoiceActivity.intent(MainActivity.this, mode));
            }

            @Override
            public void openEngines() {
                openEngineList();
            }

            @Override
            public void openSettings() {
                showSettings();
            }

            @Override
            public void stepEngine(int step) {
                int count = EngineSound.KINDS.length;
                int index = Arrays.asList(EngineSound.KINDS).indexOf(EngineSound.shown(MainActivity.this));
                chooseEngine(EngineSound.KINDS[(index + step + count) % count]);
            }

            @Override
            public void toggleTheme() {
                setDark(MainActivity.this, !dark);
            }

            @Override
            public void toggleEngine() {
                chooseEngine(EngineSound.isOn() ? null : EngineSound.shown(MainActivity.this));
            }

            @Override
            public boolean hasLiveRpm() {
                return isRpmLive();
            }

            @Override
            public void turnNeedle(float value) {
                handTarget = value;
                handUntil = SystemClock.elapsedRealtime() + HAND_IDLE_MS;
                handActive = true;
            }
        });
        shell.addView(dash, fill());
        buildSettings();
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                panelInsets.set(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                panelInsets.set(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            if (getWindowManager().getDefaultDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) {
                // The window may or may not reach behind our bar
                int below = getWindowManager().getMaximumWindowMetrics().getBounds().bottom
                        - getWindowManager().getCurrentWindowMetrics().getBounds().bottom;
                panelInsets.bottom = Math.max(panelInsets.bottom, dp(MonitorGuardService.BAR_DP) - below);
            }
            dash.setInsets(panelInsets);
            pad(settings);
            if (engineList != null) {
                pad(engineList);
            }
            return insets;
        });
        setContentView(shell);
        blendTitle();
        applyTheme();
    }

    /**
     * The monitor's window title becomes part of the picture. Full screen would be nicer, but it
     * takes the other apps along, and our bar would then cover their bottom buttons.
     */
    private void blendTitle() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int look = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND;
                int darkIcons = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
                controller.setSystemBarsAppearance(dark ? look : look | darkIcons, look | darkIcons);
            }
        }
    }

    private void pad(View view) {
        view.setPadding(panelInsets.left, panelInsets.top, panelInsets.right, panelInsets.bottom);
    }

    private static FrameLayout.LayoutParams fill() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    // --- engines ---

    private void openEngineList() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        engineList = new EngineList(this, new EngineList.Host() {
            @Override
            public void onEngineChosen(EngineSound.Kind kind) {
                chooseEngine(kind);
            }

            @Override
            public void onListClosed() {
                dash.setEmpty(false);
            }
        }, dark, landscape);
        dash.setEmpty(true);
        pad(engineList);
        shell.addView(engineList, fill());
    }

    private void chooseEngine(EngineSound.Kind kind) {
        chooseEngine(this, kind);
        showEngine();
    }

    /** null turns the sound off. */
    static void chooseEngine(Context context, EngineSound.Kind kind) {
        greetEngine = kind != null;
        EngineSound.select(context, kind);
        EngineSoundService.update(context);
    }

    private void showEngine() {
        EngineSound.Kind kind = EngineSound.shown(this);
        String note = !EngineSound.isOn() ? getString(R.string.engine_is_off)
                : EngineSound.problem() != null ? getString(R.string.engine_failed)
                : EngineSound.isLoading() ? getString(R.string.engine_loading) : null;
        dash.showEngine(kind, Arrays.asList(EngineSound.KINDS).indexOf(kind), EngineSound.isOn(), dark, note);
        if (engineList != null) {
            engineList.render();
        }
        renderSoundSettings();
    }

    private final Runnable handTicker = new Runnable() {
        @Override
        public void run() {
            mainHandler.postDelayed(this, 20);
            if (isRpmLive()) {
                handActive = false;
                greetEngine = false;
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (greetEngine && EngineSound.isOn() && !EngineSound.isLoading()) {
                greetEngine = false;
                handTarget = GREETING_RPM;
                handUntil = now + GREETING_MS;
                handActive = true;
                handRpm = Math.max(handRpm, EngineSound.CAR_IDLE);
                mainHandler.postDelayed(() -> {
                    if (handTarget == GREETING_RPM) {
                        handTarget = -1;
                        handUntil = SystemClock.elapsedRealtime() + HAND_IDLE_MS;
                    }
                }, GREETING_MS);
            }
            if (!handActive) {
                return;
            }
            boolean held = handTarget >= 0;
            if (held) {
                handUntil = now + HAND_IDLE_MS;
            }
            float target = held ? handTarget : EngineSound.CAR_IDLE;
            handRpm += (target - handRpm) * (held ? 0.16f : 0.035f);
            if (now > handUntil) {
                handActive = false;
                handRpm = 0;
            } else {
                EngineSound.onCar(handRpm, true);
            }
            dash.gauge.setRpm(handRpm);
        }
    };

    /** A new window size only needs a new layout; starting over would drop the CAN connection. */
    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (engineList != null && engineList.getParent() != null) {
            engineList.close();
        }
        shell.requestApplyInsets();
        hideSystemBar(this);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        hideSystemBar(this);
    }

    static void close() {
        MainActivity activity = onScreen == null ? null : onScreen.get();
        if (activity != null) {
            activity.finishAndRemoveTask();
        }
    }

    /** From a window to true full screen. While other windows are open, only the app itself may ask for it. */
    static void fillMonitor() {
        MainActivity activity = onScreen == null ? null : onScreen.get();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || activity == null || !activity.isInMultiWindowMode()) {
            return;
        }
        activity.requestFullscreenMode(FULLSCREEN_MODE_REQUEST_ENTER, new OutcomeReceiver<Void, Throwable>() {
            @Override
            public void onResult(Void nothing) {
                hideSystemBar(activity);
            }

            @Override
            public void onError(Throwable exc) {
                Log.w("MonitorGuard", "no full screen", exc);
            }
        });
    }

    /** Alone on the monitor, black reaches up to the edge. */
    static void hideSystemBar(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || activity.getWindow().getInsetsController() == null) {
            return;
        }
        boolean hide = activity.getWindowManager().getDefaultDisplay().getDisplayId() != Display.DEFAULT_DISPLAY
                && !activity.isInMultiWindowMode();
        WindowInsetsController bars = activity.getWindow().getInsetsController();
        if (hide) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.statusBars());
        } else {
            bars.show(WindowInsets.Type.statusBars());
        }
    }

    @Override
    public void onBackPressed() {
        if (settings.getVisibility() == View.VISIBLE) {
            settings.setVisibility(View.GONE);
        } else if (engineList != null && engineList.getParent() != null) {
            engineList.close();
        } else {
            super.onBackPressed();
        }
    }

    private boolean isRpmLive() {
        return serialPort != null && seen && System.currentTimeMillis() - updatedAtMs < 500;
    }

    // --- settings ---

    private void showSettings() {
        settings.bringToFront();
        showCredit();
        settings.setVisibility(View.VISIBLE);
        renderSoundSettings();
    }

    private void buildSettings() {
        settings = new ScrollView(this);
        settings.setBackgroundColor(0xF2060807);
        settings.setClickable(true);
        settings.setVisibility(View.GONE);
        LinearLayout page = vertical();
        page.setPadding(dp(24), dp(12), dp(24), dp(24));
        settings.addView(page);

        LinearLayout top = horizontal();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(getString(R.string.settings), 30, true), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button close = button(getString(R.string.close_mark));
        close.setContentDescription(getString(R.string.engine_close));
        close.setOnClickListener(v -> settings.setVisibility(View.GONE));
        top.addView(close, new LinearLayout.LayoutParams(dp(64), dp(52)));
        page.addView(top, matchWrap());

        themeButton = button("");
        themeButton.setOnClickListener(v -> {
            setDark(this, !dark);
        });
        Button drives = button(getString(R.string.drives));
        drives.setOnClickListener(v -> startActivity(new Intent(this, DriveLogActivity.class)));
        page.addView(row(themeButton, drives), spaced());
        if (getWindowManager().getDefaultDisplay().getDisplayId() == Display.DEFAULT_DISPLAY) {
            Button apps = button(getString(R.string.monitor_apps));      // needs typing: only on the phone
            apps.setOnClickListener(v -> startActivity(new Intent(this, MonitorSettingsActivity.class)));
            page.addView(row(apps), spaced());
        }

        creditButton = button("");
        creditButton.setOnClickListener(v -> askCredit());
        page.addView(row(creditButton), spaced());
        showCredit();

        stretchButton = button("");
        stretchButton.setOnClickListener(v -> {
            EngineSound.setStretch(this, !EngineSound.stretch(this));
            renderSoundSettings();
        });
        delayButton = button("");
        delayButton.setOnClickListener(v -> {
            EngineSound.setBuffer(this, EngineSound.buffer(this) == 0 ? 40 : EngineSound.buffer(this) == 40 ? 80 : 0);
            renderSoundSettings();
        });
        page.addView(row(stretchButton, delayButton), spaced());
        soundText = text("", 14, false);
        page.addView(soundText, spaced());

        statusText = text("", 16, true);
        page.addView(statusText, spaced());
        Button scanButton = button("Scan");
        scanButton.setOnClickListener(v -> scanUsb());
        permissionButton = button("Permission");
        permissionButton.setOnClickListener(v -> requestSelectedPermission());
        connectButton = button("Connect");
        connectButton.setOnClickListener(v -> {
            stayDisconnected = serialPort != null;
            if (serialPort == null) {
                connectSerial();
            } else {
                disconnectSerial(true);
            }
        });
        page.addView(row(scanButton, permissionButton, connectButton), spaced());
        deviceList = vertical();
        page.addView(deviceList, spaced());
        usbDetailText = text("USB: --", 13, false);
        page.addView(usbDetailText, spaced());
        framesText = text("Frames: --", 13, false);
        page.addView(framesText, spaced());

        TextView credits = text("", 11, false);
        try (java.io.InputStream in = getAssets().open("look/credits.txt")) {
            java.util.Scanner all = new java.util.Scanner(in, "UTF-8").useDelimiter("\\A");
            credits.setText(getString(R.string.photo_credits) + "\n" + (all.hasNext() ? all.next() : ""));
        } catch (IOException exc) {
            credits.setText("");
        }
        page.addView(credits, spaced());
        shell.addView(settings, fill());
    }

    private void showCredit() {
        creditButton.setText(Credit.isSet(this) ? getString(R.string.credit_left, Credit.left(this)) : getString(R.string.credit_enter));
    }

    private void askCredit() {
        android.widget.EditText amount = new android.widget.EditText(this);
        amount.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amount.setHint(R.string.credit_hint);
        LinearLayout box = vertical();
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(amount, matchWrap());
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.credit_title)
                .setMessage(getString(R.string.credit_explain, Credit.used(this)))
                .setView(box)
                .setPositiveButton(R.string.credit_save, (dialog, which) -> {
                    try {
                        Credit.set(this, Double.parseDouble(amount.getText().toString().trim()));
                    } catch (NumberFormatException exc) {
                        return;      // nothing entered
                    }
                    showCredit();
                })
                .setNeutralButton(R.string.credit_open, (dialog, which) ->
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(Credit.PAGE))))
                .setNegativeButton(R.string.engine_close, null)
                .show();
    }

    private void renderSoundSettings() {
        stretchButton.setText(getString(R.string.engine_stretch) + ": "
                + getString(EngineSound.stretch(this) ? R.string.on : R.string.engine_off));
        int buffer = EngineSound.buffer(this);
        delayButton.setText(getString(R.string.engine_delay) + ": " + getString(buffer == 0 ? R.string.engine_delay_auto
                : buffer == 40 ? R.string.engine_delay_medium : R.string.engine_delay_long));
        String stats = EngineSound.stats();
        soundText.setText(stats.isEmpty() ? getString(R.string.engine_is_off) : getString(R.string.engine_status,
                number(stats, "buffer") + number(stats, "speaker"), number(stats, "load")));
    }

    private static int number(String stats, String name) {
        java.util.regex.Matcher match = java.util.regex.Pattern.compile("\\b" + name + "=(-?\\d+)").matcher(stats);
        return match.find() ? Integer.parseInt(match.group(1)) : 0;
    }

    private LinearLayout row(View... views) {
        LinearLayout row = horizontal();
        row.setBaselineAligned(false);
        for (int i = 0; i < views.length; i++) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(56), 1);
            params.leftMargin = i == 0 ? 0 : dp(10);
            row.addView(views[i], params);
        }
        return row;
    }

    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(12);
        return params;
    }

    private void scanUsb() {
        String previousName = selectedEntry == null ? null : selectedEntry.device.getDeviceName();
        entries.clear();
        Map<String, UsbSerialDriver> driversByName = new HashMap<>();
        for (UsbSerialDriver driver : UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)) {
            driversByName.put(driver.getDevice().getDeviceName(), driver);
        }
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            entries.add(new DeviceEntry(device, driversByName.get(device.getDeviceName())));
        }
        selectedEntry = null;
        if (previousName != null) {
            for (DeviceEntry entry : entries) {
                if (entry.device.getDeviceName().equals(previousName) && entry.driver != null) {
                    selectedEntry = entry;
                    break;
                }
            }
        }
        if (selectedEntry == null && !entries.isEmpty()) {
            selectedEntry = entries.get(0);
            for (DeviceEntry entry : entries) {      // a hub or a speaker may come first
                if (entry.driver != null) {
                    selectedEntry = entry;
                    break;
                }
            }
        }
        renderDeviceList();
        renderUsbState();
    }

    private void renderDeviceList() {
        deviceList.removeAllViews();
        if (entries.isEmpty()) {
            TextView empty = text("No USB devices found.", 14, false);
            empty.setPadding(dp(16), dp(14), dp(16), dp(14));
            deviceList.addView(empty, matchWrap());
            return;
        }
        for (DeviceEntry entry : entries) {
            Button row = button((entry == selectedEntry ? "* " : "") + entry.summary());
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.setSingleLine(false);
            row.setOnClickListener(v -> {
                selectedEntry = entry;
                renderDeviceList();
                renderUsbState();
            });
            LinearLayout.LayoutParams params = matchWrap();
            params.setMargins(0, 0, 0, dp(10));
            deviceList.addView(row, params);
        }
        applyTheme();
    }

    private void selectByDeviceName(String deviceName) {
        scanUsb();
        for (DeviceEntry entry : entries) {
            if (entry.device.getDeviceName().equals(deviceName)) {
                selectedEntry = entry;
                break;
            }
        }
        renderDeviceList();
    }

    private void renderUsbState() {
        boolean connected = serialPort != null;
        boolean hasDevice = selectedEntry != null;
        boolean hasDriver = hasDevice && selectedEntry.driver != null;
        boolean hasPermission = hasDevice && usbManager.hasPermission(selectedEntry.device);
        permissionButton.setEnabled(hasDevice && !hasPermission && !connected);
        connectButton.setEnabled((hasDevice && hasDriver && hasPermission) || connected);
        connectButton.setText(connected ? "Disconnect" : "Connect");

        if (!hasDevice) {
            usbDetailText.setText("USB: no device visible. Check OTG cable, adapter power, and Pixel USB host mode.");
            if (!connected) {
                setStatus("No USB-CAN adapter selected.");
            }
        } else {
            UsbDevice device = selectedEntry.device;
            String driver = hasDriver ? selectedEntry.driver.getClass().getSimpleName() : "NOT FOUND";
            String detail = "USB visible: YES\n"
                    + "Permission: " + (hasPermission ? "GRANTED" : "NOT GRANTED") + "\n"
                    + "Serial driver: " + driver + "\n"
                    + "Ports: " + (hasDriver ? selectedEntry.driver.getPorts().size() : 0) + "\n"
                    + "Vendor/Product: " + DeviceEntry.hex(device.getVendorId()) + " / " + DeviceEntry.hex(device.getProductId()) + "\n"
                    + "Device: " + device.getDeviceName();
            usbDetailText.setText(detail);
            if (!connected && !hasDriver) {
                setStatus("USB is visible, but no serial driver matched. Confirm SLCAN/CDC ACM firmware.");
            } else if (!connected && !hasPermission) {
                setStatus("Grant USB permission before connecting.");
            } else if (!connected) {
                setStatus("Ready. Tap Connect to send SLCAN setup and start reading.");
            }
        }
        applyTheme();
    }

    private void requestSelectedPermission() {
        if (selectedEntry == null) {
            setStatus("Select a USB device first.");
            return;
        }
        UsbDevice device = selectedEntry.device;
        if (usbManager.hasPermission(device)) {
            setStatus("USB permission already granted.");
            renderUsbState();
            return;
        }
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, flags));
        setStatus("Requested Android USB permission.");
    }

    private void connectSerial() {
        if (selectedEntry == null || selectedEntry.driver == null) {
            setStatus("No supported serial device selected.");
            renderUsbState();
            return;
        }
        UsbDevice device = selectedEntry.device;
        if (!usbManager.hasPermission(device)) {
            setStatus("USB permission is required first.");
            renderUsbState();
            return;
        }
        if (selectedEntry.driver.getPorts().isEmpty()) {
            setStatus("Serial driver found, but it exposes no ports.");
            return;
        }

        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            setStatus("Failed to open USB device connection.");
            return;
        }

        UsbSerialPort port = selectedEntry.driver.getPorts().get(0);
        try {
            port.open(connection);
            port.setParameters(SERIAL_BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            usbConnection = connection;
            serialPort = port;
            resetVehicleState();
            lastLineMs = SystemClock.elapsedRealtime();
            setupSlcan(port);
            CanLog.start(this);
            startReaderThread(port, ++connectionGeneration);
            setStatus("SLCAN open. Waiting for CAN frames 0x124 / 0x13F / 0x3D0.");
        } catch (IOException | RuntimeException exc) {
            safeClose(port, connection);
            usbConnection = null;
            serialPort = null;
            Log.w("CanLink", "connect failed", exc);
            setStatus("Connect failed: " + exc.getMessage());
        }
        renderUsbState();
    }

    private void setupSlcan(UsbSerialPort port) throws IOException {
        writeCommand(port, "C\r");
        sleepQuietly(60);
        writeCommand(port, "S" + SLCAN_BITRATE_CODE + "\r");
        sleepQuietly(60);
        writeCommand(port, "O\r");
        sleepQuietly(60);
    }

    private void writeCommand(UsbSerialPort port, String command) throws IOException {
        port.write(command.getBytes(StandardCharsets.US_ASCII), 500);
    }

    private void startReaderThread(UsbSerialPort port, int generation) {
        reading = true;
        readerThread = new Thread(() -> readLoop(port, generation), "slcan-reader");
        readerThread.start();
    }

    private void readLoop(UsbSerialPort port, int generation) {
        byte[] buffer = new byte[4096];
        StringBuilder line = new StringBuilder(96);
        try {
            while (reading && generation == connectionGeneration) {
                int count = port.read(buffer, 200);
                for (int i = 0; i < count; i++) {
                    char c = (char) (buffer[i] & 0xFF);
                    if (c == '\r' || c == '\n') {
                        if (line.length() > 0) {
                            processSlcanLine(line.toString(), generation);
                            line.setLength(0);
                        }
                    } else if (c >= 32 && c <= 126) {
                        line.append(c);
                        if (line.length() > 128) {
                            line.setLength(0);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException exc) {
            if (reading) {
                mainHandler.post(() -> {
                    setStatus("Read failed: " + exc.getMessage());
                    disconnectSerial(false);
                });
            }
        }
    }

    private void processSlcanLine(String rawLine, int generation) {
        if (generation != connectionGeneration) {
            return;
        }
        CanFrame frame = parseSlcanFrame(rawLine.trim());
        if (frame != null) {
            lastLineMs = SystemClock.elapsedRealtime();
            CanLog.onFrame(frame.id, frame.data);
            if (frame.id == 0x314 && frame.data.length >= 3) {
                SpeedLight.onCarSpeed((frame.data[1] << 8 | frame.data[2]) / 128.0);
            }
        }
        if (frame == null || !isRelevantCanId(frame.id)) {
            return;
        }
        RpmDecoded decoded = decodeRpm(frame.id, frame.data);
        if (decoded != null) {
            EngineSound.onCar(decoded.rpm, frame.id == 0x124);
        }
        if (!uiActive) {
            return;
        }
        mainHandler.post(() -> {
            if (uiActive && generation == connectionGeneration) {
                handleCanFrame(frame);
            }
        });
    }

    private boolean isRelevantCanId(int canId) {
        return canId == 0x124 || canId == 0x13F;
    }

    private CanFrame parseSlcanFrame(String line) {
        if (line.length() < 5) {
            return null;
        }
        char type = line.charAt(0);
        int idDigits;
        int dlcIndex;
        if (type == 't') {
            idDigits = 3;
            dlcIndex = 4;
        } else if (type == 'T') {
            idDigits = 8;
            dlcIndex = 9;
        } else {
            return null;
        }
        if (line.length() <= dlcIndex) {
            return null;
        }
        int id;
        int dlc;
        try {
            id = Integer.parseInt(line.substring(1, 1 + idDigits), 16);
            dlc = Character.digit(line.charAt(dlcIndex), 16);
        } catch (RuntimeException exc) {
            return null;
        }
        if (dlc < 0 || dlc > 8) {
            return null;
        }
        int dataStart = dlcIndex + 1;
        if (line.length() < dataStart + dlc * 2) {
            return null;
        }
        int[] data = new int[dlc];
        try {
            for (int i = 0; i < dlc; i++) {
                data[i] = Integer.parseInt(line.substring(dataStart + i * 2, dataStart + i * 2 + 2), 16);
            }
        } catch (RuntimeException exc) {
            return null;
        }
        return new CanFrame(id, data, line);
    }

    private void handleCanFrame(CanFrame frame) {
        String idText = String.format(Locale.US, "%03X", frame.id & 0x7FF);
        rememberFrame(idText, frame.dataText());

        RpmDecoded decoded = decodeRpm(frame.id, frame.data);
        if (decoded != null) {
            long now = System.currentTimeMillis();
            boolean primaryStale = "124".equals(source) && now - updatedAtMs > 250;
            boolean useFrame = frame.id == 0x124 || !"124".equals(source) || primaryStale;
            if (useFrame) {
                rpm = decoded.rpm;
                raw = String.format(Locale.US, "0x%04X", decoded.raw);
                source = idText;
                seen = true;
                updatedAtMs = now;
            }
        }
        scheduleVehicleRender();
    }

    private void scheduleVehicleRender() {
        if (renderScheduled || !uiActive) {
            return;
        }
        renderScheduled = true;
        mainHandler.postDelayed(() -> {
            renderScheduled = false;
            if (uiActive) {
                renderVehicleState();
            }
        }, 50);
    }

    private RpmDecoded decodeRpm(int canId, int[] data) {
        if ((canId != 0x124 && canId != 0x13F) || data.length < 3) {
            return null;
        }
        int rawValue = (data[1] << 8) | data[2];
        return new RpmDecoded(rawValue / 4.0, rawValue);
    }

    private void rememberFrame(String id, String dataText) {
        frames.remove(id);
        frames.put(id, dataText);
        while (frames.size() > 8) {
            Iterator<String> iterator = frames.keySet().iterator();
            if (iterator.hasNext()) {
                frames.remove(iterator.next());
            }
        }
    }

    private void renderVehicleState() {
        boolean live = isRpmLive();
        if (live) {
            dash.gauge.setRpm((float) rpm);
        } else if (!handActive) {
            dash.gauge.setRpm(0);
        }
        dash.showLink(getString(serialPort == null ? R.string.link_none : CanLog.state()), MusicAssistant.effort(this));
        if (settings.getVisibility() != View.VISIBLE) {
            return;
        }
        renderSoundSettings();
        if (serialPort != null) {
            setStatus(live ? source + "  " + Math.round(rpm) + " rpm  " + raw : "Connected. Waiting for fresh RPM frames.");
        }
        if (frames.isEmpty()) {
            framesText.setText("Frames: --");
        } else {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<String, String> entry : frames.entrySet()) {
                lines.add(entry.getKey() + ": " + entry.getValue());
            }
            framesText.setText("Frames:\n" + TextUtils.join("\n", lines));
        }
    }

    private void resetVehicleState() {
        rpm = 0;
        source = null;
        raw = null;
        seen = false;
        updatedAtMs = 0;
        frames.clear();
        renderVehicleState();
    }

    private synchronized void disconnectSerial(boolean sendClose) {
        reading = false;
        connectionGeneration++;
        if (serialPort != null) {
            CanLog.stop();
        }
        UsbSerialPort port = serialPort;
        UsbDeviceConnection connection = usbConnection;
        readerThread = null;
        serialPort = null;
        usbConnection = null;
        if (port != null) {
            if (sendClose) {
                try {
                    writeCommand(port, "C\r");
                } catch (IOException ignored) {
                }
            }
            try {
                port.close();
            } catch (IOException ignored) {
            }
        }
        if (connection != null) {
            connection.close();
        }
        if (connectButton != null) {
            connectButton.setText("Connect");
        }
        if (statusText != null) {
            setStatus("Disconnected.");
        }
        renderUsbState();
    }

    private void safeClose(UsbSerialPort port, UsbDeviceConnection connection) {
        try {
            port.close();
        } catch (IOException ignored) {
        }
        connection.close();
    }

    private void updateClock() {
        Date now = new Date();
        dash.clock.setText(new SimpleDateFormat("H:mm", Locale.US).format(now));
        dash.date.setText(new SimpleDateFormat("M月d日 E", Locale.JAPAN).format(now));
    }

    private void setStatus(String text) {
        statusText.setText(text);
    }

    private void applyTheme() {
        dash.setDark(dark);
        blendTitle();
        themeButton.setText(dark ? R.string.mode_dark : R.string.mode_light);
        paintTree(settings);
        showEngine();
    }

    private void paintTree(View view) {
        if (view instanceof Button) {
            Button button = (Button) view;
            button.setTextColor(Look.TEXT);
            button.setBackground(cardDrawable(Color.TRANSPARENT, Color.parseColor("#4A524E"), dp(3)));
            button.setAlpha(button.isEnabled() ? 1f : 0.4f);
        } else if (view instanceof TextView) {
            ((TextView) view).setTextColor(Look.TEXT);
        } else if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                paintTree(((ViewGroup) view).getChildAt(i));
            }
        }
    }

    private TextView text(String value, int sp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(sp);
        tv.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setLineSpacing(dp(2), 1.0f);
        return tv;
    }

    private Button button(String value) {
        Button btn = new Button(this);
        btn.setText(value);
        btn.setTextSize(14);
        btn.setAllCaps(false);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setMinHeight(0);
        btn.setMinWidth(0);
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        return btn;
    }

    private LinearLayout horizontal() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private GradientDrawable cardDrawable(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class DeviceEntry {
        final UsbDevice device;
        final UsbSerialDriver driver;

        DeviceEntry(UsbDevice device, UsbSerialDriver driver) {
            this.device = device;
            this.driver = driver;
        }

        String summary() {
            String driverName = driver == null ? "no serial driver" : driver.getClass().getSimpleName();
            return hex(device.getVendorId()) + ":" + hex(device.getProductId()) + "  " + driverName;
        }

        static String hex(int value) {
            return String.format(Locale.US, "0x%04X", value);
        }
    }

    private static final class CanFrame {
        final int id;
        final int[] data;
        final String line;

        CanFrame(int id, int[] data, String line) {
            this.id = id;
            this.data = data;
            this.line = line;
        }

        String dataText() {
            List<String> bytes = new ArrayList<>();
            for (int value : data) {
                bytes.add(String.format(Locale.US, "%02X", value));
            }
            return TextUtils.join(" ", bytes);
        }
    }

    private static final class RpmDecoded {
        final double rpm;
        final int raw;

        RpmDecoded(double rpm, int raw) {
            this.rpm = rpm;
            this.raw = raw;
        }
    }
}
