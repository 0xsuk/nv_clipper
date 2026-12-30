package com.nvclipper.android;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.annotation.SuppressLint;
import android.app.ActivityOptions;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Does what only the system may do, by pressing its buttons on the phone's screen: "Force stop" on an app's
 * settings page, and "Allow" when the system asks about Bluetooth. Nothing but the settings app is read,
 * and only while this runs.
 */
final class PhoneSettings {
    private static final String TAG = "PhoneSettings";
    private static final String SETTINGS = "com.android.settings";
    /** The hidden twin of BluetoothAdapter.ACTION_REQUEST_ENABLE */
    private static final String REQUEST_DISABLE = "android.bluetooth.adapter.action.REQUEST_DISABLE";
    private static final String[] STOP = {"強制停止", "Force stop"};
    private static final String[] BACK = {"上へ移動", "戻る", "前に戻る", "Navigate up", "Back"};
    private static final String[] ALL_DEVICES = {"すべて表示", "See all"};
    private static final long PAGE_MS = 5000;
    private static final long BLUETOOTH_START_MS = 2500;
    private static final long CONNECT_MS = 12000;
    private static final long DIALOG_MS = 2500;
    private static final long STEP_MS = 120;

    private final AccessibilityService service;
    private final Handler main = new Handler(Looper.getMainLooper());

    PhoneSettings(AccessibilityService service) {
        this.service = service;
    }

    /** Tells on the main thread whether the app has ended. */
    void stop(String packageName, Consumer<Boolean> done) {
        run("stop " + packageName, () -> pressStop(packageName), done);
    }

    void switchBluetooth(boolean on) {
        run("bluetooth " + (on ? "on" : "off"), () -> pressAllow(on), done -> { });
    }

    /** Connects a speaker or headphones paired before, and sends the sound there. */
    void connectBluetooth(String name) {
        connectBluetooth(name, 0);
    }

    /** Two devices can have the same name; which: 0 for the first of them. */
    private void connectBluetooth(String name, int which) {
        run("connect", () -> {
            if (!isBluetoothOn(service)) {
                if (!pressAllow(true)) {
                    return false;
                }
                SystemClock.sleep(BLUETOOTH_START_MS);
            }
            return isConnected(service, name) || pressDevice(name, which);
        }, pressed -> {
            if (pressed) {
                moveSound(name, which, SystemClock.uptimeMillis() + CONNECT_MS);
            }
        });
    }

    private void moveSound(String name, int which, long until) {
        if (isConnected(service, name) && Output.choose(service, Output.BLUETOOTH) == null) {
            Log.i(TAG, "sound to the bluetooth device");
        } else if (SystemClock.uptimeMillis() < until) {
            main.postDelayed(() -> moveSound(name, which, until), 700);
        } else if (which == 0 && !isConnected(service, name)) {
            connectBluetooth(name, 1);
        } else {
            Log.w(TAG, "the bluetooth device did not answer");
        }
    }

    private boolean pressDevice(String name, int which) {
        open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        AccessibilityNodeInfo device = waitFor(PAGE_MS / 2, null, name);
        if (device == null) {
            AccessibilityNodeInfo all = waitFor(STEP_MS, null, ALL_DEVICES);
            device = all == null || !all.performAction(AccessibilityNodeInfo.ACTION_CLICK) ? null : waitFor(PAGE_MS / 2, null, name);
        }
        if (device != null && which > 0) {
            AccessibilityNodeInfo page = device;
            while (page.getParent() != null) {
                page = page.getParent();
            }
            List<AccessibilityNodeInfo> same = new ArrayList<>();
            collect(page, name, same);
            device = same.size() > which ? button(same.get(which)) : null;
        }
        boolean pressed = device != null && device.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        SystemClock.sleep(1500);      // leaving at once would stop the attempt
        service.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
        return pressed;
    }

    /** Paired devices that play sound, by the name in the phone's settings. */
    @SuppressLint("MissingPermission")
    static List<String> speakers(Context context) {
        List<String> names = new ArrayList<>();
        BluetoothAdapter adapter = context.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter != null && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            for (BluetoothDevice device : adapter.getBondedDevices()) {      // empty while Bluetooth is off
                BluetoothClass type = device.getBluetoothClass();
                if (type != null && type.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                    String name = device.getAlias() == null ? device.getName() : device.getAlias();
                    if (name != null && !names.contains(name)) {
                        names.add(name);
                    }
                }
            }
            if (!names.isEmpty()) {
                context.getSharedPreferences("bluetooth", Context.MODE_PRIVATE).edit()
                        .putString("speakers", String.join("\n", names)).apply();
            }
        }
        String known = context.getSharedPreferences("bluetooth", Context.MODE_PRIVATE).getString("speakers", "");
        return names.isEmpty() && !known.isEmpty() ? Arrays.asList(known.split("\n")) : names;
    }

    private static boolean isConnected(Context context, String name) {
        for (AudioDeviceInfo device : context.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if ((device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || device.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET
                    || device.getType() == AudioDeviceInfo.TYPE_BLE_SPEAKER) && name.contentEquals(device.getProductName())) {
                return true;
            }
        }
        return false;
    }

    static boolean isBluetoothOn(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BLUETOOTH_ON, 0) != 0;
    }

    private void run(String what, BooleanSupplier work, Consumer<Boolean> done) {
        new Thread(() -> {
            boolean worked = false;
            readWindows(true);
            try {
                worked = work.getAsBoolean();
            } catch (RuntimeException exc) {
                Log.w(TAG, what, exc);
            }
            readWindows(false);
            Log.i(TAG, what + (worked ? ": done" : ": failed"));
            boolean result = worked;
            main.post(() -> done.accept(result));
        }, "phone-settings").start();
    }

    private boolean pressAllow(boolean on) {
        service.startActivity(new Intent(on ? BluetoothAdapter.ACTION_REQUEST_ENABLE : REQUEST_DISABLE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
        AccessibilityNodeInfo allow = waitFor(PAGE_MS, "android:id/button1");
        return allow != null && allow.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private void readWindows(boolean on) {
        AccessibilityServiceInfo info = service.getServiceInfo();
        if (info != null) {
            int flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            info.flags = on ? info.flags | flag : info.flags & ~flag;
            service.setServiceInfo(info);
        }
    }

    private void open(Intent page) {
        service.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                        | Intent.FLAG_ACTIVITY_NO_HISTORY | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
    }

    private boolean pressStop(String packageName) {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)));
        AccessibilityNodeInfo stop = waitFor(PAGE_MS, null, STOP);
        if (stop == null) {
            Log.w(TAG, "no stop button on the settings page");
            return false;
        }
        SystemClock.sleep(300);      // the page first shows the button before it knows whether the app runs
        stop = waitFor(STEP_MS, null, STOP);
        boolean stopped;
        if (stop == null) {
            stopped = false;
        } else if (!stop.isEnabled()) {
            stopped = true;          // it wasn't running
        } else {
            stop.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            AccessibilityNodeInfo ok = waitFor(DIALOG_MS, "android:id/button1", "OK");
            stopped = ok != null && ok.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            SystemClock.sleep(500);
        }
        AccessibilityNodeInfo back = waitFor(STEP_MS, null, BACK);
        if (back != null) {
            back.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return stopped;
    }

    private AccessibilityNodeInfo waitFor(long timeoutMs, String id, String... words) {
        long until = SystemClock.uptimeMillis() + timeoutMs;
        do {
            AccessibilityNodeInfo found = find(id, words);
            if (found != null) {
                return found;
            }
            SystemClock.sleep(STEP_MS);
        } while (SystemClock.uptimeMillis() < until);
        return null;
    }

    private AccessibilityNodeInfo find(String id, String... words) {
        SparseArray<List<AccessibilityWindowInfo>> all = service.getWindowsOnAllDisplays();
        List<AccessibilityWindowInfo> windows = all.get(Display.DEFAULT_DISPLAY);
        if (windows == null) {
            return null;
        }
        for (AccessibilityWindowInfo window : windows) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !SETTINGS.contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) {
                continue;
            }
            if (id != null) {
                List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(id);
                if (!byId.isEmpty()) {
                    return byId.get(0);
                }
            }
            AccessibilityNodeInfo found = search(root, Arrays.asList(words));
            if (found != null) {
                return button(found);
            }
        }
        return null;
    }

    /** The settings page doesn't answer a search by text, so every part is looked at. */
    private static AccessibilityNodeInfo search(AccessibilityNodeInfo node, List<String> words) {
        if (words.contains(String.valueOf(node.getText())) || words.contains(String.valueOf(node.getContentDescription()))) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo found = child == null ? null : search(child, words);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void collect(AccessibilityNodeInfo node, String word, List<AccessibilityNodeInfo> into) {
        if (word.contentEquals(String.valueOf(node.getText()))) {
            into.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (node.getChild(i) != null) {
                collect(node.getChild(i), word, into);
            }
        }
    }

    /** The writing itself is often not what can be pressed. */
    private static AccessibilityNodeInfo button(AccessibilityNodeInfo node) {
        for (AccessibilityNodeInfo at = node; at != null; at = at.getParent()) {
            if (at.isClickable()) {
                return at;
            }
        }
        return node;
    }
}
