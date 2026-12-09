package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import com.virtualstage.model.StageConstants;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory InputEvent injection service for managed VirtualStage virtual displays.
 * Reflection patterns follow scrcpy's InputManager wrapper for Android 11-17 compatibility.
 */
@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
final class InputInjectionService {

    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private final VirtualDisplayPool pool;
    private final AtomicBoolean running;

    private final Object inputManager;
    private final Method injectInputEventMethod;
    private final boolean injectHasTargetUid;
    private final Method setDisplayIdMethod;
    private final String backendName;
    private final int physicalTouchDeviceId;
    private volatile boolean useTouchDeviceFallback = false;

    InputInjectionService(VirtualDisplayPool pool, AtomicBoolean running) {
        this.pool = pool;
        this.running = running;

        Method setDisp = null;
        try {
            setDisp = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable ignored) {
            try {
                setDisp = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
                setDisp.setAccessible(true);
            } catch (Throwable t) {
                Log.w(TAG, "InputEvent.setDisplayId unavailable: " + t.getMessage());
            }
        }
        this.setDisplayIdMethod = setDisp;

        Object mgr = null;
        Method inject = null;
        boolean hasTargetUid = false;
        String backend = "none";

        // 1. Android 14+ (API 34-37): InputManagerGlobal
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = imgClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            mgr = getInstance.invoke(null);
            if (mgr != null) {
                try {
                    inject = imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    inject.setAccessible(true);
                    backend = "InputManagerGlobal";
                } catch (NoSuchMethodException e) {
                    inject = imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class, int.class);
                    inject.setAccessible(true);
                    hasTargetUid = true;
                    backend = "InputManagerGlobal(uid)";
                }
            }
        } catch (Throwable ignored) {
            mgr = null;
            inject = null;
        }

        // 2. Android 11-13 (API 30-33): InputManager.getInstance()
        if (mgr == null || inject == null) {
            try {
                Class<?> imClass = Class.forName("android.hardware.input.InputManager");
                Method getInstance = imClass.getDeclaredMethod("getInstance");
                getInstance.setAccessible(true);
                mgr = getInstance.invoke(null);
                if (mgr != null) {
                    inject = imClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    inject.setAccessible(true);
                    hasTargetUid = false;
                    backend = "InputManager";
                }
            } catch (Throwable ignored) {
                mgr = null;
                inject = null;
            }
        }

        // 3. Fallback: ServiceManager("input") -> IInputManager$Stub.asInterface
        if (mgr == null || inject == null) {
            try {
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "input");
                if (binder != null) {
                    Class<?> stubClass = Class.forName("android.hardware.input.IInputManager$Stub");
                    mgr = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
                    if (mgr != null) {
                        inject = mgr.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                        hasTargetUid = false;
                        backend = "IInputManager";
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "IInputManager fallback failed: " + t.getMessage());
            }
        }

        this.inputManager = mgr;
        this.injectInputEventMethod = inject;
        this.injectHasTargetUid = hasTargetUid;
        this.backendName = backend;
        this.physicalTouchDeviceId = resolvePhysicalTouchDeviceId();
        Log.i(TAG, "InputInjectionService backend=" + backendName
                + " setDisplayId=" + (setDisplayIdMethod != null)
                + " touchDevId=" + physicalTouchDeviceId);
    }

    private static int resolvePhysicalTouchDeviceId() {
        try {
            int[] ids = InputDevice.getDeviceIds();
            if (ids != null) {
                for (int id : ids) {
                    if (id <= 0) continue;
                    InputDevice dev = InputDevice.getDevice(id);
                    if (dev == null || dev.isVirtual()) continue;
                    if ((dev.getSources() & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN) {
                        return id;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    boolean isReady() {
        return inputManager != null && injectInputEventMethod != null && setDisplayIdMethod != null;
    }

    String getBackendName() {
        return backendName;
    }

    boolean injectTap(int displayId, float x, float y) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady()) return false;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        float startX = x + (rng.nextFloat() - 0.5f) * 3.0f;
        float startY = y + (rng.nextFloat() - 0.5f) * 3.0f;
        PointerTracker tracker = new PointerTracker();
        long downAt = SystemClock.uptimeMillis();
        PointerTracker.TouchFrame down = tracker.apply('D', 0, startX, startY, downAt);
        if (down == null || !injectTouchFrame(slot, down)) return false;

        long holdMs = 55L + rng.nextInt(61); // 55..115 ms natural finger contact duration
        long midMs = holdMs / 2L;
        try {
            Thread.sleep(midMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Real touch panels typically emit a tiny finger-settle MOVE before UP.
        float midX = startX + (rng.nextFloat() - 0.5f) * 1.4f;
        float midY = startY + (rng.nextFloat() - 0.5f) * 1.4f;
        PointerTracker.TouchFrame move = tracker.apply('M', 0, midX, midY, SystemClock.uptimeMillis());
        if (move != null) {
            injectTouchFrame(slot, move);
        }
        try {
            Thread.sleep(Math.max(15L, holdMs - midMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long upAt = SystemClock.uptimeMillis();
        if (upAt <= downAt) upAt = downAt + holdMs;
        float endX = midX + (rng.nextFloat() - 0.5f) * 1.0f;
        float endY = midY + (rng.nextFloat() - 0.5f) * 1.0f;
        PointerTracker.TouchFrame up = tracker.apply('U', 0, endX, endY, upAt);
        return up != null && injectTouchFrame(slot, up);
    }

    boolean injectKey(int displayId, int keyCode) {
        VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
        if (slot == null || !isReady() || keyCode <= 0) return false;
        long downAt = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(
                downAt, downAt, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        if (!injectEventOnDisplay(down, displayId)) return false;
        long holdMs = 25L + ThreadLocalRandom.current().nextInt(41);
        try {
            Thread.sleep(holdMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long upAt = SystemClock.uptimeMillis();
        if (upAt <= downAt) upAt = downAt + holdMs;
        KeyEvent up = new KeyEvent(
                downAt, upAt, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        return injectEventOnDisplay(up, displayId);
    }

    void handleInputStream(String cmdLine, InputStream rawIn) throws IOException {
        int displayId = DaemonCommandParser.parseInputStreamDisplayId(cmdLine);
        VirtualDisplayPool.StageSlot initialSlot = activeSlot(displayId);
        if (initialSlot == null || !isReady()) {
            Log.w(TAG, "INPUT_STREAM rejected for D#" + displayId + " (ready=" + isReady() + ")");
            return;
        }
        PointerTracker tracker = new PointerTracker();
        try {
            while (running.get()) {
                String line = DaemonCommandParser.readAsciiLine(rawIn, 256);
                if (line == null) break;
                DaemonCommandParser.InputStreamEvent ev = DaemonCommandParser.parseInputStreamLine(line);
                if (ev == null) continue;

                VirtualDisplayPool.StageSlot slot = activeSlot(displayId);
                if (slot == null) break;

                long now = SystemClock.uptimeMillis();
                switch (ev.type) {
                    case TOUCH: {
                        PointerTracker.TouchFrame frame = tracker.apply(ev.actionChar, ev.pointerId, ev.x, ev.y, now);
                        if (frame != null) {
                            injectTouchFrame(slot, frame);
                        }
                        break;
                    }
                    case KEY:
                        injectKey(displayId, ev.keyCode);
                        break;
                    case RESET: {
                        PointerTracker.TouchFrame cancel = tracker.cancelAll(now);
                        if (cancel != null) {
                            injectTouchFrame(slot, cancel);
                        }
                        break;
                    }
                }
            }
        } finally {
            VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
            PointerTracker.TouchFrame cancel = tracker.cancelAll(SystemClock.uptimeMillis());
            if (cancel != null && slot != null && !slot.frameHolder.released) {
                injectTouchFrame(slot, cancel);
            }
        }
    }

    private VirtualDisplayPool.StageSlot activeSlot(int displayId) {
        if (displayId <= 0) return null;
        VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
        if (slot == null || slot.frameHolder.released) return null;
        return slot;
    }

    private boolean injectTouchFrame(VirtualDisplayPool.StageSlot slot, PointerTracker.TouchFrame frame) {
        if (!isReady()) return false;
        int[] bounds = resolveDisplayBounds(slot);
        float maxX = Math.max(0f, bounds[0] - 1f);
        float maxY = Math.max(0f, bounds[1] - 1f);

        int count = frame.pointerCount;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        for (int i = 0; i < count; i++) {
            MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
            p.id = frame.pointerIds[i];
            p.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = p;

            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = clamp(frame.xs[i], 0f, maxX);
            c.y = clamp(frame.ys[i], 0f, maxY);
            if (frame.isUpOrCancel) {
                c.pressure = 0f;
                c.size = 0f;
                c.touchMajor = 0f;
                c.touchMinor = 0f;
                c.toolMajor = 0f;
                c.toolMinor = 0f;
                c.orientation = 0f;
            } else {
                float major = 22f + rng.nextFloat() * 18f; // 22..40 px realistic fingertip pad
                float minor = major * (0.72f + rng.nextFloat() * 0.22f);
                c.pressure = 0.28f + rng.nextFloat() * 0.34f; // 0.28..0.62
                c.size = 0.045f + rng.nextFloat() * 0.045f;   // 0.045..0.090
                c.touchMajor = major;
                c.touchMinor = minor;
                c.toolMajor = major;
                c.toolMinor = minor;
                c.orientation = (rng.nextFloat() - 0.5f) * 0.5f;
            }
            coords[i] = c;
        }

        int devId = (!useTouchDeviceFallback && physicalTouchDeviceId > 0) ? physicalTouchDeviceId : 0;
        if (obtainAndInjectTouch(slot.displayId, frame, count, props, coords, devId)) {
            return true;
        }
        if (devId != 0) {
            useTouchDeviceFallback = true;
            Log.w(TAG, "injectTouchFrame fell back from touchDevId=" + devId + " to 0 on D#" + slot.displayId);
            return obtainAndInjectTouch(slot.displayId, frame, count, props, coords, 0);
        }
        return false;
    }

    private boolean obtainAndInjectTouch(
            int displayId,
            PointerTracker.TouchFrame frame,
            int count,
            MotionEvent.PointerProperties[] props,
            MotionEvent.PointerCoords[] coords,
            int deviceId
    ) {
        MotionEvent event = MotionEvent.obtain(
                frame.downTimeMs,
                frame.eventTimeMs,
                frame.androidAction,
                count,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                deviceId,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
        );
        if (event == null) return false;
        try {
            return injectEventOnDisplay(event, displayId);
        } finally {
            event.recycle();
        }
    }

    private boolean injectEventOnDisplay(InputEvent event, int displayId) {
        try {
            setDisplayIdMethod.invoke(event, displayId);
            Object res = injectHasTargetUid
                    ? injectInputEventMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC, -1)
                    : injectInputEventMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            Log.w(TAG, "injectEventOnDisplay D#" + displayId + " failed: " + t.getMessage());
            return false;
        }
    }

    private int[] resolveDisplayBounds(VirtualDisplayPool.StageSlot slot) {
        VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
        return new int[] { geo.logicalWidth, geo.logicalHeight };
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
