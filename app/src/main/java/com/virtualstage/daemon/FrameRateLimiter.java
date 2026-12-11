package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import com.virtualstage.model.StageConstants;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Caps the render rate of staged apps by writing a per-uid frame-rate override into
 * SurfaceFlinger (ISurfaceComposer transaction 1039, OPlus/AOSP-private "backdoor" override).
 *
 * The override throttles the app's own Choreographer/RenderThread, unlike
 * VirtualDisplayConfig#setRequestedRefreshRate which only paces compositing.
 * OPlus VRR drops the override whenever it re-votes (touch, animation), so the desired
 * state is re-asserted every {@link #REASSERT_MS}. Uids that are no longer wanted
 * (unstaged, back on Display 0, shared with a Display 0 task) are cleared with fps=0.
 */
final class FrameRateLimiter {

    interface Source {
        /** uid -> fps cap (>0) for apps that must be capped right now. */
        Map<Integer, Integer> desiredLimits() throws Exception;
    }

    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final int SF_TRANSACTION_FRAME_RATE_OVERRIDE = 1039;
    private static final String SF_DESCRIPTOR = "android.ui.ISurfaceComposer";
    private static final long REASSERT_MS = 100L;
    private static final long REFRESH_MS = 1000L;

    private final Source source;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<Integer, Integer> applied = new HashMap<>();
    private volatile boolean unsupported = false;
    private Thread thread;
    private IBinder sf;

    FrameRateLimiter(Source source) {
        this.source = source;
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        thread = new Thread(this::loop, "VirtualStage-FpsLimiter");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running.set(false);
        Thread t = thread;
        if (t != null) t.interrupt();
        clearAll();
    }

    private void loop() {
        Map<Integer, Integer> desired = new HashMap<>();
        long lastRefresh = 0L;
        while (running.get() && !unsupported) {
            try {
                long now = System.currentTimeMillis();
                if (now - lastRefresh >= REFRESH_MS) {
                    lastRefresh = now;
                    try {
                        desired = new HashMap<>(source.desiredLimits());
                    } catch (Throwable t) {
                        Log.w(TAG, "FpsLimiter source failed: " + t.getMessage());
                    }
                    for (Integer uid : new java.util.ArrayList<>(applied.keySet())) {
                        if (!desired.containsKey(uid)) {
                            send(uid, 0f);
                            applied.remove(uid);
                        }
                    }
                }
                for (Map.Entry<Integer, Integer> e : desired.entrySet()) {
                    send(e.getKey(), e.getValue());
                    applied.put(e.getKey(), e.getValue());
                }
                Thread.sleep(REASSERT_MS);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                Log.w(TAG, "FpsLimiter loop error: " + t.getMessage());
                try { Thread.sleep(1000L); } catch (InterruptedException ie) { break; }
            }
        }
        clearAll();
    }

    private void clearAll() {
        synchronized (applied) {
            for (Integer uid : new java.util.ArrayList<>(applied.keySet())) {
                send(uid, 0f);
            }
            applied.clear();
        }
    }

    @SuppressLint("PrivateApi")
    private boolean send(int uid, float fps) {
        if (unsupported) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            if (sf == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Method getService = sm.getMethod("getService", String.class);
                sf = (IBinder) getService.invoke(null, "SurfaceFlinger");
                if (sf == null) return false;
            }
            data.writeInterfaceToken(SF_DESCRIPTOR);
            data.writeInt(uid);
            data.writeFloat(fps);
            sf.transact(SF_TRANSACTION_FRAME_RATE_OVERRIDE, data, reply, 0);
            return true;
        } catch (Throwable t) {
            sf = null;
            Log.w(TAG, "FpsLimiter transact failed uid=" + uid + ": " + t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
