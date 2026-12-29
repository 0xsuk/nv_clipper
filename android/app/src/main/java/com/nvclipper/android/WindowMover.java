package com.nvclipper.android;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityManager;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Puts the windows on the monitor where the layout wants them. Android ignores a size given for a
 * window that is already open, so this does what a hand would do: drag a title to the side for half
 * of the monitor, drag the line between the halves, double-tap a title for everything.
 */
final class WindowMover {
    private static final String TAG = "WindowMover";
    private static final int FRONT_MS = 2500;
    private static final int NEAR = 40;                 // pixels; a gap remains between the halves
    private static final long MOVE_MS = 700;            // until a window has settled
    private static final long OPEN_MS = 4000;

    interface Opener {
        void open(String packageName);
    }

    private final AccessibilityService service;
    private final Opener opener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("window-mover");
    private final Handler worker;
    private volatile int order;
    /**
     * The left and right window of the system's own pair, which come to the front together. A window
     * that merely stands on that side would be covered by the pair, so it has to be dragged there again.
     */
    private final String[] pair = new String[2];

    WindowMover(AccessibilityService service, Opener opener) {
        this.service = service;
        this.opener = opener;
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    void close() {
        order++;
        thread.quit();
    }

    /** A newer order replaces one that is still being carried out. */
    void arrange(MonitorLayout layout, int displayId, Rect area) {
        int mine = ++order;
        worker.post(() -> {
            for (int i = layout.panes.size() - 1; i >= 0 && mine == order; i--) {
                place(layout, i, displayId, area, mine);
            }
            if (layout.panes.size() == 2 && mine == order) {
                setMiddle(layout, displayId, area);
            }
        });
    }

    private void place(MonitorLayout layout, int index, int displayId, Rect area, int mine) {
        String name = layout.panes.get(index);
        MonitorTasks.Entry task = MonitorTasks.list(service, displayId).get(name);
        if (task == null) {
            main.post(() -> opener.open(name));
            long until = SystemClock.uptimeMillis() + OPEN_MS;
            while (task == null && SystemClock.uptimeMillis() < until && mine == order) {
                SystemClock.sleep(300);
                task = MonitorTasks.list(service, displayId).get(name);
            }
            if (task == null) {
                Log.w(TAG, name + " did not open");
                return;
            }
            SystemClock.sleep(MOVE_MS);
        } else if (task.fullScreen && !layout.isFullScreen(service, name)) {
            main.post(() -> opener.open(name));      // comes back as a window with a title bar
            SystemClock.sleep(2 * MOVE_MS);
            task = MonitorTasks.list(service, displayId).get(name);
            if (task == null) {
                return;
            }
        } else {
            service.getSystemService(ActivityManager.class).moveTaskToFront(task.id, 0);
        }
        if (layout.isFullScreen(service, name)) {
            for (int attempt = 0; attempt < 3 && mine == order && !task.fullScreen; attempt++) {
                SystemClock.sleep(450);      // only the front window may ask
                main.post(MainActivity::fillMonitor);
                SystemClock.sleep(MOVE_MS);
                task = MonitorTasks.list(service, displayId).get(name);
                if (task == null) {
                    return;
                }
                Log.i(TAG, name + (task.fullScreen ? " fills the monitor" : " is still a window"));
            }
            return;
        }
        for (int attempt = 0; attempt < 3 && mine == order; attempt++) {
            Rect now = task.bounds;
            if (task.fullScreen) {
                Log.w(TAG, name + " stays in full screen");      // a touch would hit the app itself
                return;
            }
            boolean fits = layout.panes.size() == 1
                    ? near(now.left, area.left) && near(now.right, area.right)
                    : index == 0 ? near(now.left, area.left) && !near(now.right, area.right)
                            : near(now.right, area.right) && !near(now.left, area.left);
            boolean paired = layout.panes.size() == 1 || name.equals(pair[index]);
            if (fits && paired && near(now.bottom, area.bottom)) {
                return;
            }
            SystemClock.sleep(attempt == 0 ? 450 : 200);
            // Another window in front would get the touches
            Map<String, MonitorTasks.Entry> tasks = MonitorTasks.list(service, displayId);
            long until = SystemClock.uptimeMillis() + FRONT_MS;
            while (mine == order && !tasks.isEmpty() && !tasks.keySet().iterator().next().equals(name)
                    && SystemClock.uptimeMillis() < until) {
                SystemClock.sleep(150);
                tasks = MonitorTasks.list(service, displayId);
            }
            if (mine != order || tasks.isEmpty() || !tasks.keySet().iterator().next().equals(name)) {
                Log.w(TAG, name + " did not come to the front");
                return;
            }
            now = tasks.get(name).bounds;
            if (tasks.get(name).fullScreen) {
                return;
            }
            for (int side = 0; side < 2; side++) {
                if (name.equals(pair[side])) {
                    pair[side] = null;
                }
            }
            int titleX = (Math.max(now.left, area.left) + Math.min(now.right, area.right)) / 2;      // the visible part
            int titleY = Math.max(area.top, now.top) + Math.round(23 * density());
            Path path = new Path();
            path.moveTo(titleX, titleY);
            if (layout.panes.size() == 1) {
                GestureDescription.Builder taps = new GestureDescription.Builder().setDisplayId(displayId);
                taps.addStroke(new GestureDescription.StrokeDescription(path, 0, 40));
                taps.addStroke(new GestureDescription.StrokeDescription(path, 130, 40));
                perform(taps.build());
            } else {
                path.lineTo(index == 0 ? area.left + 2 : area.right - 3, area.centerY());
                perform(new GestureDescription.Builder().setDisplayId(displayId)
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, 420)).build());
                pair[index] = name;
            }
            SystemClock.sleep(MOVE_MS);
            task = MonitorTasks.list(service, displayId).get(name);
            if (task == null) {
                return;
            }
            Log.i(TAG, name + " " + now.toShortString() + " -> " + task.bounds.toShortString());
        }
    }

    private void setMiddle(MonitorLayout layout, int displayId, Rect area) {
        MonitorTasks.Entry left = MonitorTasks.list(service, displayId).get(layout.panes.get(0));
        int middle = layout.place(layout.panes.get(0), area).right;
        if (left == null || near(left.bounds.right, middle) || near(left.bounds.right, area.right)) {
            return;
        }
        Path path = new Path();
        path.moveTo(left.bounds.right + 8, area.centerY());
        path.lineTo(middle, area.centerY());
        perform(new GestureDescription.Builder().setDisplayId(displayId)
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 500)).build());
    }

    private void perform(GestureDescription gesture) {
        CountDownLatch done = new CountDownLatch(1);
        AccessibilityService.GestureResultCallback callback = new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription description) {
                done.countDown();
            }

            @Override
            public void onCancelled(GestureDescription description) {
                Log.w(TAG, "gesture was interrupted");
                done.countDown();
            }
        };
        if (!service.dispatchGesture(gesture, callback, main)) {
            Log.w(TAG, "gestures are not allowed");
            return;
        }
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
    }

    private float density() {
        return MonitorApps.findMonitor(service) == null ? 1.5f
                : service.createDisplayContext(MonitorApps.findMonitor(service)).getResources().getDisplayMetrics().density;
    }

    private static boolean near(int a, int b) {
        return Math.abs(a - b) < NEAR;
    }
}
