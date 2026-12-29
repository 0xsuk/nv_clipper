package com.nvclipper.android;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import android.text.TextUtils;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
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
    private static final int MAX_RPM = 8000;
    private static final int SERIAL_BAUD = 115200;
    private static final int SLCAN_BITRATE_CODE = 6;
    private static final int PARKING_BRAKE_ID = 0x3D0;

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
    private boolean uiActive;
    private boolean reconnectOnStart;
    private String reconnectDeviceName;
    private boolean renderScheduled;
    private boolean dark;

    private LinearLayout root;
    private LinearLayout deviceList;
    private GaugeView gaugeView;
    private Button permissionButton;
    private Button connectButton;
    private Button themeButton;
    private TextView clockText;
    private TextView dateText;
    private TextView statusText;
    private TextView rpmText;
    private TextView sourceText;
    private TextView rawText;
    private TextView ageText;
    private TextView parkingText;
    private TextView lightsText;
    private TextView warningText;
    private TextView framesText;
    private TextView usbDetailText;

    private double rpm;
    private String source;
    private String raw;
    private Boolean parkingBrake;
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
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                setStatus("USB device attached.");
                scanUsb();
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                disconnectSerial(false);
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        configureWindow();
        buildUi();
        registerUsbReceiver();
        scanUsb();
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
        if (monitor == null || current == null || current.getDisplayId() == monitor.getDisplayId()) {
            return;
        }
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(monitor.getDisplayId()).toBundle());
    }

    @Override
    protected void onStart() {
        super.onStart();
        uiActive = true;
        startUiTickers();
        scanUsb();
        if (reconnectOnStart) {
            setStatus("Reconnecting CAN adapter...");
            mainHandler.postDelayed(this::tryReconnectAfterResume, 300);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanUsb();
    }

    @Override
    protected void onStop() {
        uiActive = false;
        if (serialPort != null) {
            reconnectOnStart = true;
            reconnectDeviceName = selectedEntry == null ? null : selectedEntry.device.getDeviceName();
            disconnectSerial(true);
        }
        stopUiTickers();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        unregisterReceiver(usbReceiver);
        disconnectSerial(true);
        super.onDestroy();
    }

    private void startUiTickers() {
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.removeCallbacks(freshnessTicker);
        clockTicker.run();
        freshnessTicker.run();
    }

    private void stopUiTickers() {
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.removeCallbacks(freshnessTicker);
        renderScheduled = false;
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
        setWindowBars(Color.parseColor("#F7F7F8"), true);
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
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        FrameLayout shell = new FrameLayout(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        int baseLeft = dp(landscape ? 28 : 18);
        int baseTop = dp(landscape ? 20 : 14);
        int baseRight = dp(18);
        int baseBottom = dp(landscape ? 20 : 18);
        root.setPadding(baseLeft, baseTop, baseRight, baseBottom);
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT
        ));
        shell.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        themeButton = button("Dark");
        themeButton.setOnClickListener(v -> {
            dark = !dark;
            applyTheme();
        });
        if (!landscape) {
            FrameLayout.LayoutParams themeParams = new FrameLayout.LayoutParams(dp(70), dp(44), Gravity.TOP | Gravity.RIGHT);
            themeParams.setMargins(0, dp(10), dp(10), 0);
            shell.addView(themeButton, themeParams);
        }
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            int top;
            int bottom;
            int left;
            int right;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
                left = bars.left;
                right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            root.setPadding(baseLeft + left, baseTop + top, baseRight + right, baseBottom + bottom);
            if (!landscape) {
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) themeButton.getLayoutParams();
                params.setMargins(0, top + dp(10), right + dp(10), 0);
                themeButton.setLayoutParams(params);
            }
            return insets;
        });
        setContentView(shell);

        if (landscape) {
            buildLandscapeContent();
        } else {
            buildPortraitContent();
        }

        applyTheme();
    }

    private void buildPortraitContent() {
        LinearLayout clockRow = buildClockRow(100, 86);
        root.addView(clockRow, matchWrap());

        LinearLayout gaugeCard = buildGaugeCard(dp(292), 52, 13);
        LinearLayout.LayoutParams gaugeParams = matchWrap();
        gaugeParams.setMargins(0, dp(12), 0, dp(10));
        root.addView(gaugeCard, gaugeParams);

        addControlsAndData(root, false);
    }

    private void buildLandscapeContent() {
        LinearLayout left = vertical();
        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f);
        leftParams.setMargins(0, 0, dp(14), 0);
        root.addView(left, leftParams);

        LinearLayout right = vertical();
        root.addView(right, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout clockRow = buildClockRow(160, 0);
        LinearLayout.LayoutParams themeParams = new LinearLayout.LayoutParams(dp(70), dp(44));
        themeParams.setMargins(dp(12), 0, 0, 0);
        clockRow.addView(themeButton, themeParams);
        left.addView(clockRow, matchWrap());
        LinearLayout gaugeCard = buildGaugeCard(dp(292), 52, 13);
        LinearLayout.LayoutParams gaugeParams = matchWrap();
        gaugeParams.setMargins(0, dp(10), 0, dp(10));
        left.addView(gaugeCard, gaugeParams);

        statusText = text("Select USB-CAN adapter, grant permission, then connect.", 16, false);
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.setMargins(0, 0, 0, dp(10));
        left.addView(statusText, statusParams);

        warningText = text("Check tire pressure on the front left wheel.", 17, true);
        warningText.setPadding(dp(18), dp(16), dp(18), dp(16));
        left.addView(warningText, matchWrap());

        addControlsAndData(right, true);
    }

    private LinearLayout buildClockRow(int dateWidthDp, int rightPaddingDp) {
        LinearLayout clockRow = horizontal();
        clockRow.setGravity(Gravity.BOTTOM);
        clockRow.setPadding(0, 0, dp(rightPaddingDp), 0);

        clockText = text("--:--", 58, true);
        clockText.setIncludeFontPadding(false);
        clockRow.addView(clockText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        dateText = text("--", 14, false);
        dateText.setGravity(Gravity.RIGHT | Gravity.BOTTOM);
        clockRow.addView(dateText, new LinearLayout.LayoutParams(dp(dateWidthDp), LinearLayout.LayoutParams.WRAP_CONTENT));
        return clockRow;
    }

    private LinearLayout buildGaugeCard(int gaugeHeight, int rpmSp, int unitSp) {
        LinearLayout gaugeCard = card();
        gaugeCard.setOrientation(LinearLayout.VERTICAL);

        gaugeView = new GaugeView(this);
        LinearLayout.LayoutParams gaugeViewParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                gaugeHeight
        );
        gaugeCard.addView(gaugeView, gaugeViewParams);
        rpmText = text("0", rpmSp, true);
        rpmText.setGravity(Gravity.CENTER);
        rpmText.setIncludeFontPadding(false);
        gaugeCard.addView(rpmText, matchWrap());
        TextView rpmUnit = text("RPM", unitSp, true);
        rpmUnit.setGravity(Gravity.CENTER);
        rpmUnit.setLetterSpacing(0.26f);
        gaugeCard.addView(rpmUnit, matchWrap());
        return gaugeCard;
    }

    private void addControlsAndData(LinearLayout parent, boolean landscape) {
        if (!landscape) {
            statusText = text("Select USB-CAN adapter, grant permission, then connect.", 16, false);
            LinearLayout.LayoutParams statusParams = matchWrap();
            statusParams.setMargins(0, 0, 0, dp(10));
            parent.addView(statusText, statusParams);
        }

        LinearLayout actions = horizontal();
        parent.addView(actions, matchWrap());
        Button scanButton = button("Scan");
        scanButton.setOnClickListener(v -> scanUsb());
        actions.addView(scanButton, new LinearLayout.LayoutParams(0, dp(56), 1));
        permissionButton = button("Permission");
        permissionButton.setOnClickListener(v -> requestSelectedPermission());
        LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(0, dp(56), 1);
        middle.setMargins(dp(10), 0, 0, 0);
        actions.addView(permissionButton, middle);
        connectButton = button("Connect");
        connectButton.setOnClickListener(v -> {
            if (serialPort == null) {
                connectSerial();
            } else {
                disconnectSerial(true);
            }
        });
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, dp(56), 1);
        right.setMargins(dp(10), 0, 0, 0);
        actions.addView(connectButton, right);

        if (!landscape) {
            Button monitorButton = button("Monitor apps");
            monitorButton.setOnClickListener(v -> startActivity(new Intent(this, MonitorSettingsActivity.class)));
            LinearLayout.LayoutParams monitorParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
            monitorParams.setMargins(0, dp(10), 0, 0);
            parent.addView(monitorButton, monitorParams);
        }

        LinearLayout infoGrid = horizontal();
        LinearLayout.LayoutParams gridParams = matchWrap();
        gridParams.setMargins(0, dp(landscape ? 10 : 12), 0, 0);
        parent.addView(infoGrid, gridParams);
        infoGrid.addView(metricCard("Average Fuel Economy", "28.6 MPG"), new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1));
        LinearLayout.LayoutParams gridRight = new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1);
        gridRight.setMargins(dp(10), 0, 0, 0);
        lightsText = metricValueCard(infoGrid, "Headlights", "--", gridRight);

        LinearLayout stateGrid = horizontal();
        LinearLayout.LayoutParams stateGridParams = matchWrap();
        stateGridParams.setMargins(0, dp(10), 0, 0);
        parent.addView(stateGrid, stateGridParams);
        parkingText = metricValueCard(stateGrid, "Parking Brake", "--", new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1));
        LinearLayout.LayoutParams stateRight = new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1);
        stateRight.setMargins(dp(10), 0, 0, 0);
        sourceText = metricValueCard(stateGrid, "Source", "--", stateRight);

        LinearLayout rawGrid = horizontal();
        LinearLayout.LayoutParams rawGridParams = matchWrap();
        rawGridParams.setMargins(0, dp(10), 0, 0);
        parent.addView(rawGrid, rawGridParams);
        rawText = metricValueCard(rawGrid, "Raw RPM", "--", new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1));
        LinearLayout.LayoutParams ageRight = new LinearLayout.LayoutParams(0, dp(landscape ? 92 : 96), 1);
        ageRight.setMargins(dp(10), 0, 0, 0);
        ageText = metricValueCard(rawGrid, "Age", "--", ageRight);

        if (!landscape) {
            warningText = text("Check tire pressure on the front left wheel.", 17, true);
            warningText.setPadding(dp(18), dp(18), dp(18), dp(18));
            LinearLayout.LayoutParams warningParams = matchWrap();
            warningParams.setMargins(0, dp(12), 0, 0);
            parent.addView(warningText, warningParams);
        }

        usbDetailText = text("USB: --", 13, false);
        usbDetailText.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams usbParams = matchWrap();
        usbParams.setMargins(0, dp(landscape ? 10 : 12), 0, 0);
        parent.addView(usbDetailText, usbParams);

        TextView devicesTitle = text("USB Devices", 18, true);
        LinearLayout.LayoutParams devicesTitleParams = matchWrap();
        devicesTitleParams.setMargins(0, dp(landscape ? 10 : 14), 0, dp(8));
        parent.addView(devicesTitle, devicesTitleParams);
        deviceList = vertical();
        parent.addView(deviceList, matchWrap());

        framesText = text("Frames: --", 13, false);
        framesText.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams framesParams = matchWrap();
        framesParams.setMargins(0, dp(landscape ? 10 : 12), 0, 0);
        parent.addView(framesText, framesParams);
    }

    private LinearLayout metricCard(String label, String value) {
        LinearLayout card = card();
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        TextView labelView = text(label, 11, true);
        labelView.setLetterSpacing(0.08f);
        card.addView(labelView, matchWrap());
        TextView valueView = text(value, 26, true);
        LinearLayout.LayoutParams valueParams = matchWrap();
        valueParams.setMargins(0, dp(8), 0, 0);
        card.addView(valueView, valueParams);
        return card;
    }

    private TextView metricValueCard(LinearLayout parent, String label, String value, LinearLayout.LayoutParams params) {
        LinearLayout card = metricCard(label, value);
        TextView valueView = (TextView) card.getChildAt(1);
        parent.addView(card, params);
        return valueView;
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
                if (entry.device.getDeviceName().equals(previousName)) {
                    selectedEntry = entry;
                    break;
                }
            }
        }
        if (selectedEntry == null && !entries.isEmpty()) {
            selectedEntry = entries.get(0);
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
            setupSlcan(port);
            startReaderThread(port, ++connectionGeneration);
            setStatus("SLCAN open. Waiting for CAN frames 0x124 / 0x13F / 0x3D0.");
        } catch (IOException | RuntimeException exc) {
            safeClose(port, connection);
            usbConnection = null;
            serialPort = null;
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
        byte[] buffer = new byte[256];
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
        if (!uiActive || generation != connectionGeneration) {
            return;
        }
        CanFrame frame = parseSlcanFrame(rawLine.trim());
        if (frame == null || !isRelevantCanId(frame.id)) {
            return;
        }
        mainHandler.post(() -> {
            if (uiActive && generation == connectionGeneration) {
                handleCanFrame(frame);
            }
        });
    }

    private boolean isRelevantCanId(int canId) {
        return canId == 0x124 || canId == 0x13F || canId == PARKING_BRAKE_ID;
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

        Boolean brake = decodeParkingBrake(frame.id, frame.data);
        if (brake != null) {
            parkingBrake = brake;
        }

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

    private Boolean decodeParkingBrake(int canId, int[] data) {
        if (canId != PARKING_BRAKE_ID || data.length < 2) {
            return null;
        }
        if (data[1] == 0x40) {
            return true;
        }
        if (data[1] == 0x00) {
            return false;
        }
        return null;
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
        long age = updatedAtMs == 0 ? -1 : System.currentTimeMillis() - updatedAtMs;
        boolean live = seen && age >= 0 && age < 500;
        gaugeView.setRpm((float) Math.max(0, Math.min(MAX_RPM, rpm)));
        rpmText.setText(String.format(Locale.US, "%,.0f", rpm));
        sourceText.setText(source == null ? "--" : source);
        rawText.setText(raw == null ? "--" : raw);
        ageText.setText(age < 0 ? "--" : age + " ms");
        parkingText.setText(parkingBrake == null ? "--" : parkingBrake ? "ON" : "OFF");
        lightsText.setText("--");
        if (serialPort != null) {
            if (live) {
                setStatus((source == null ? "CAN" : source) + " " + Math.round(rpm) + " rpm");
            } else {
                setStatus("Connected. Waiting for fresh RPM frames.");
            }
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
        parkingBrake = null;
        seen = false;
        updatedAtMs = 0;
        frames.clear();
        renderVehicleState();
    }

    private synchronized void disconnectSerial(boolean sendClose) {
        reading = false;
        connectionGeneration++;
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
        clockText.setText(new SimpleDateFormat("h:mm a", Locale.US).format(now));
        dateText.setText(new SimpleDateFormat("EEE, MMM d", Locale.US).format(now).toUpperCase(Locale.US));
    }

    private void setStatus(String text) {
        statusText.setText(text);
    }

    private void applyTheme() {
        int bg = dark ? Color.parseColor("#111317") : Color.parseColor("#F7F7F8");
        int text = dark ? Color.parseColor("#F5F6F8") : Color.parseColor("#050505");
        int muted = dark ? Color.parseColor("#9A9DA6") : Color.parseColor("#72747B");
        int card = dark ? Color.parseColor("#1B1D22") : Color.WHITE;
        int border = dark ? Color.parseColor("#2F333B") : Color.parseColor("#E1E3E7");
        int red = Color.parseColor("#FF2A1F");
        root.setBackgroundColor(bg);
        setWindowBars(bg, !dark);
        themeButton.setText(dark ? "Light" : "Dark");
        themeButton.setTextColor(text);
        themeButton.setBackground(cardDrawable(card, border, dp(12)));
        themeButton.setAlpha(0.92f);
        gaugeView.setTheme(dark, text, muted, card, border, red);
        paintTree(root, text, muted, card, border, red);
        warningText.setTextColor(red);
    }

    private void setWindowBars(int color, boolean light) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(color);
            getWindow().setNavigationBarColor(color);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(light ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : 0);
        }
    }

    private void paintTree(View view, int text, int muted, int card, int border, int red) {
        if (view instanceof TextView) {
            TextView tv = (TextView) view;
            String value = String.valueOf(tv.getText());
            tv.setTextColor(value.startsWith("SLCAN") ? red : text);
            if (value.startsWith("USB") || value.startsWith("Frames") || value.contains("Waiting") || value.contains("Ready") || value.contains("No USB")) {
                tv.setTextColor(muted);
            }
            if (tv.getPaddingLeft() > 0 && !(view instanceof Button)) {
                tv.setBackground(cardDrawable(card, border, dp(12)));
            }
        }
        if (view instanceof Button) {
            Button btn = (Button) view;
            btn.setTextColor(text);
            btn.setBackground(cardDrawable(card, border, dp(12)));
            btn.setAlpha(btn.isEnabled() ? 1f : 0.46f);
        }
        if (view instanceof LinearLayout) {
            LinearLayout group = (LinearLayout) view;
            Object tag = group.getTag();
            if ("card".equals(tag)) {
                group.setBackground(cardDrawable(card, border, dp(14)));
            }
            for (int i = 0; i < group.getChildCount(); i++) {
                paintTree(group.getChildAt(i), text, muted, card, border, red);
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

    private LinearLayout card() {
        LinearLayout card = vertical();
        card.setTag("card");
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        return card;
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
