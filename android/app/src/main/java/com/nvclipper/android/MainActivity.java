package com.nvclipper.android;

import android.app.Activity;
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
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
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
        clockTicker.run();
        freshnessTicker.run();
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanUsb();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        unregisterReceiver(usbReceiver);
        disconnectSerial(true);
        super.onDestroy();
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
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(28), dp(22), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT
        ));
        setContentView(scroll);

        LinearLayout top = horizontal();
        top.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(top, matchWrap());

        LinearLayout titleGroup = vertical();
        top.addView(titleGroup, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView kicker = text("SLCAN / PIXEL 9A", 12, true);
        kicker.setLetterSpacing(0.14f);
        titleGroup.addView(kicker, matchWrap());
        TextView title = text("NV Clipper", 38, true);
        title.setIncludeFontPadding(false);
        titleGroup.addView(title, matchWrap());

        themeButton = button("Dark");
        themeButton.setOnClickListener(v -> {
            dark = !dark;
            applyTheme();
        });
        top.addView(themeButton, new LinearLayout.LayoutParams(dp(86), dp(54)));

        LinearLayout clockRow = horizontal();
        clockRow.setGravity(Gravity.BOTTOM);
        LinearLayout.LayoutParams clockRowParams = matchWrap();
        clockRowParams.setMargins(0, dp(16), 0, 0);
        root.addView(clockRow, clockRowParams);
        clockText = text("--:--", 58, true);
        clockText.setIncludeFontPadding(false);
        clockRow.addView(clockText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        dateText = text("--", 14, false);
        dateText.setGravity(Gravity.RIGHT | Gravity.BOTTOM);
        clockRow.addView(dateText, new LinearLayout.LayoutParams(dp(126), LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout gaugeCard = card();
        gaugeCard.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gaugeParams = matchWrap();
        gaugeParams.setMargins(0, dp(18), 0, dp(14));
        root.addView(gaugeCard, gaugeParams);

        gaugeView = new GaugeView(this);
        LinearLayout.LayoutParams gaugeViewParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(340)
        );
        gaugeCard.addView(gaugeView, gaugeViewParams);
        rpmText = text("0", 56, true);
        rpmText.setGravity(Gravity.CENTER);
        rpmText.setIncludeFontPadding(false);
        gaugeCard.addView(rpmText, matchWrap());
        TextView rpmUnit = text("RPM", 13, true);
        rpmUnit.setGravity(Gravity.CENTER);
        rpmUnit.setLetterSpacing(0.26f);
        gaugeCard.addView(rpmUnit, matchWrap());

        statusText = text("Select USB-CAN adapter, grant permission, then connect.", 16, false);
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.setMargins(0, 0, 0, dp(12));
        root.addView(statusText, statusParams);

        LinearLayout actions = horizontal();
        root.addView(actions, matchWrap());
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

        LinearLayout infoGrid = horizontal();
        LinearLayout.LayoutParams gridParams = matchWrap();
        gridParams.setMargins(0, dp(14), 0, 0);
        root.addView(infoGrid, gridParams);
        infoGrid.addView(metricCard("Average Fuel Economy", "28.6 MPG"), new LinearLayout.LayoutParams(0, dp(108), 1));
        LinearLayout.LayoutParams gridRight = new LinearLayout.LayoutParams(0, dp(108), 1);
        gridRight.setMargins(dp(10), 0, 0, 0);
        lightsText = metricValueCard(infoGrid, "Headlights", "--", gridRight);

        LinearLayout stateGrid = horizontal();
        LinearLayout.LayoutParams stateGridParams = matchWrap();
        stateGridParams.setMargins(0, dp(10), 0, 0);
        root.addView(stateGrid, stateGridParams);
        parkingText = metricValueCard(stateGrid, "Parking Brake", "--", new LinearLayout.LayoutParams(0, dp(108), 1));
        LinearLayout.LayoutParams stateRight = new LinearLayout.LayoutParams(0, dp(108), 1);
        stateRight.setMargins(dp(10), 0, 0, 0);
        sourceText = metricValueCard(stateGrid, "Source", "--", stateRight);

        LinearLayout rawGrid = horizontal();
        LinearLayout.LayoutParams rawGridParams = matchWrap();
        rawGridParams.setMargins(0, dp(10), 0, 0);
        root.addView(rawGrid, rawGridParams);
        rawText = metricValueCard(rawGrid, "Raw RPM", "--", new LinearLayout.LayoutParams(0, dp(108), 1));
        LinearLayout.LayoutParams ageRight = new LinearLayout.LayoutParams(0, dp(108), 1);
        ageRight.setMargins(dp(10), 0, 0, 0);
        ageText = metricValueCard(rawGrid, "Age", "--", ageRight);

        warningText = text("Check tire pressure on the front left wheel.", 17, true);
        warningText.setPadding(dp(18), dp(18), dp(18), dp(18));
        LinearLayout.LayoutParams warningParams = matchWrap();
        warningParams.setMargins(0, dp(14), 0, 0);
        root.addView(warningText, warningParams);

        usbDetailText = text("USB: --", 13, false);
        usbDetailText.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams usbParams = matchWrap();
        usbParams.setMargins(0, dp(14), 0, 0);
        root.addView(usbDetailText, usbParams);

        TextView devicesTitle = text("USB Devices", 18, true);
        LinearLayout.LayoutParams devicesTitleParams = matchWrap();
        devicesTitleParams.setMargins(0, dp(18), 0, dp(8));
        root.addView(devicesTitle, devicesTitleParams);
        deviceList = vertical();
        root.addView(deviceList, matchWrap());

        framesText = text("Frames: --", 13, false);
        framesText.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams framesParams = matchWrap();
        framesParams.setMargins(0, dp(14), 0, 0);
        root.addView(framesText, framesParams);

        applyTheme();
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
            startReaderThread(port);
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

    private void startReaderThread(UsbSerialPort port) {
        reading = true;
        readerThread = new Thread(() -> readLoop(port), "slcan-reader");
        readerThread.start();
    }

    private void readLoop(UsbSerialPort port) {
        byte[] buffer = new byte[256];
        StringBuilder line = new StringBuilder(96);
        try {
            while (reading) {
                int count = port.read(buffer, 200);
                for (int i = 0; i < count; i++) {
                    char c = (char) (buffer[i] & 0xFF);
                    if (c == '\r' || c == '\n') {
                        if (line.length() > 0) {
                            processSlcanLine(line.toString());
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

    private void processSlcanLine(String rawLine) {
        CanFrame frame = parseSlcanFrame(rawLine.trim());
        if (frame == null) {
            return;
        }
        mainHandler.post(() -> handleCanFrame(frame));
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
        renderVehicleState();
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
        applyTheme();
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
        UsbSerialPort port = serialPort;
        UsbDeviceConnection connection = usbConnection;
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
