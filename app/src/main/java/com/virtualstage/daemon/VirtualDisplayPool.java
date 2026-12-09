package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;
import com.virtualstage.model.StageConfig;
import com.virtualstage.model.StageConstants;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns isolated VirtualDisplay slots, their ImageReader frame holders,
 * per-display WakeLocks, and slot allocation / reaping lifecycle.
 */
@SuppressLint("PrivateApi")
final class VirtualDisplayPool {

    interface TaskQuery {
        List<StageDaemon.TaskSummary> queryTasksOnDisplay(int displayId) throws Exception;
    }

    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final long STAGING_GRACE_MS = 3000L;
    static final long EMPTY_REAP_GRACE_MS = 1000L;
    static final int MAX_SLOTS = 6;

    private final DisplayManager displayManager;
    private final PowerManager powerManager;
    private final HandlerThread frameThread = new HandlerThread("VirtualStage-Frames");
    private final Handler frameHandler;

    private final Object vdLock = new Object();
    private final LinkedHashMap<Integer, StageSlot> slots = new LinkedHashMap<>();
    private final AtomicLong slotSeq = new AtomicLong(0L);
    private final AtomicLong totalFrameCount = new AtomicLong(0L);
    private final AtomicLong lastFrameMs = new AtomicLong(0L);

    VirtualDisplayPool(DisplayManager displayManager, PowerManager powerManager) {
        this.displayManager = displayManager;
        this.powerManager = powerManager;
        this.frameThread.start();
        this.frameHandler = new Handler(frameThread.getLooper());
    }

    long getTotalFrameCount() {
        return totalFrameCount.get();
    }

    long getLastFrameMs() {
        return lastFrameMs.get();
    }

    StageSlot findSlotByDisplayId(int displayId) {
        synchronized (vdLock) {
            return slots.get(displayId);
        }
    }

    List<StageSlot> snapshotSlots() {
        synchronized (vdLock) {
            return new ArrayList<>(slots.values());
        }
    }

    int ensureVirtualDisplayForConfig(StageConfig cfg, TaskQuery query) {
        int[] mainSpec = cfg.getMatchMainDisplay() ? queryMainDisplaySpec() : null;
        int[] spec = resolveSlotSpec(cfg, mainSpec, null);
        return ensureVirtualDisplay(spec[0], spec[1], spec[2], query);
    }

    int createVirtualDisplayForConfig(StageConfig cfg, TaskQuery query) {
        reapDeadSlots(query);
        int[] mainSpec = cfg.getMatchMainDisplay() ? queryMainDisplaySpec() : null;
        int[] spec = resolveSlotSpec(cfg, mainSpec, null);
        synchronized (vdLock) {
            if (slots.size() >= MAX_SLOTS) {
                throw new IllegalStateException("virtual display limit reached (max=" + MAX_SLOTS + ")");
            }
            return createSlotLocked(spec[0], spec[1], spec[2]).displayId;
        }
    }

    int ensureVirtualDisplay(int w, int h, int dpi, TaskQuery query) {
        reapDeadSlots(query);
        synchronized (vdLock) {
            for (StageSlot slot : slots.values()) {
                if (slot.width == w && slot.height == h && slot.dpi == dpi && slot.ownerTaskId <= 0) {
                    return slot.displayId;
                }
            }
            return createSlotLocked(w, h, dpi).displayId;
        }
    }

    static int[] resolveSlotSpec(StageConfig cfg, int[] mainDisplaySpec, Boolean preferLandscape) {
        boolean useMain = cfg.getMatchMainDisplay()
                && mainDisplaySpec != null
                && mainDisplaySpec.length >= 3
                && mainDisplaySpec[0] > 0
                && mainDisplaySpec[1] > 0
                && mainDisplaySpec[2] > 0;
        int baseW = useMain ? mainDisplaySpec[0] : cfg.getVirtualWidth();
        int baseH = useMain ? mainDisplaySpec[1] : cfg.getVirtualHeight();
        int rawDpi = useMain ? mainDisplaySpec[2] : cfg.getVirtualDpi();
        int safeW = StageConfig.Companion.sanitizeDimension(baseW, StageConfig.MIN_VIRTUAL_WIDTH, StageConfig.MAX_VIRTUAL_WIDTH);
        int safeH = StageConfig.Companion.sanitizeDimension(baseH, StageConfig.MIN_VIRTUAL_HEIGHT, StageConfig.MAX_VIRTUAL_HEIGHT);
        int safeDpi = Math.max(StageConfig.MIN_VIRTUAL_DPI, Math.min(StageConfig.MAX_VIRTUAL_DPI, rawDpi));
        int[] dims = resolveSlotDimensions(safeW, safeH, preferLandscape);
        return new int[] { dims[0], dims[1], safeDpi };
    }

    int[] queryMainDisplaySpec() {
        try {
            android.view.Display display = displayManager.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (display == null) return null;
            Class<?> diClass = Class.forName("android.view.DisplayInfo");
            Object info = diClass.getConstructor().newInstance();
            display.getClass().getMethod("getDisplayInfo", diClass).invoke(display, info);
            int lw = diClass.getField("logicalWidth").getInt(info);
            int lh = diClass.getField("logicalHeight").getInt(info);
            int dpi = diClass.getField("logicalDensityDpi").getInt(info);
            if (lw > 0 && lh > 0 && dpi > 0) {
                return new int[] { lw, lh, dpi };
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static int[] resolveSlotDimensions(int cfgW, int cfgH, Boolean preferLandscape) {
        if (preferLandscape == null) {
            return new int[] { cfgW, cfgH };
        }
        int shortSide = Math.min(cfgW, cfgH);
        int longSide = Math.max(cfgW, cfgH);
        return preferLandscape ? new int[] { longSide, shortSide } : new int[] { shortSide, longSide };
    }

    int allocateSlotForTask(int taskId, StageConfig cfg, Boolean preferLandscape, TaskQuery query) {
        long deadline = System.currentTimeMillis() + STAGING_GRACE_MS;
        for (StageSlot slot : snapshotSlots()) {
            if (slot.ownerTaskId == taskId) {
                slot.stagingDeadlineMs = deadline;
                slot.emptySinceMs = 0L;
                return slot.displayId;
            }
            try {
                for (StageDaemon.TaskSummary t : query.queryTasksOnDisplay(slot.displayId)) {
                    if (t.taskId == taskId) {
                        slot.ownerTaskId = taskId;
                        slot.stagingDeadlineMs = deadline;
                        slot.emptySinceMs = 0L;
                        return slot.displayId;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        reapDeadSlots(query);
        int[] mainSpec = cfg.getMatchMainDisplay() ? queryMainDisplaySpec() : null;
        int[] spec = resolveSlotSpec(cfg, mainSpec, preferLandscape);
        int w = spec[0];
        int h = spec[1];
        int dpi = spec[2];
        synchronized (vdLock) {
            for (StageSlot slot : slots.values()) {
                if (slot.ownerTaskId <= 0 && slot.width == w && slot.height == h && slot.dpi == dpi) {
                    try {
                        if (query.queryTasksOnDisplay(slot.displayId).isEmpty()) {
                            slot.ownerTaskId = taskId;
                            slot.stagingDeadlineMs = deadline;
                            slot.emptySinceMs = 0L;
                            return slot.displayId;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            StageSlot created = createSlotLocked(w, h, dpi);
            created.ownerTaskId = taskId;
            created.stagingDeadlineMs = deadline;
            created.emptySinceMs = 0L;
            return created.displayId;
        }
    }

    static boolean shouldReapEmptySlot(long nowMs, long stagingDeadlineMs, long emptySinceMs) {
        return nowMs >= stagingDeadlineMs
                && emptySinceMs > 0L
                && (nowMs - emptySinceMs) >= EMPTY_REAP_GRACE_MS;
    }

    void reapReturnedTaskSlot(int taskId, TaskQuery query) {
        if (taskId > 0) {
            synchronized (vdLock) {
                for (StageSlot slot : snapshotSlots()) {
                    if (slot.ownerTaskId == taskId) {
                        slot.stagingDeadlineMs = 0L;
                        slot.emptySinceMs = 1L;
                    }
                }
            }
        }
        reapDeadSlots(query);
    }

    void reapDeadSlots(TaskQuery query) {
        long now = System.currentTimeMillis();
        for (StageSlot slot : snapshotSlots()) {
            if (slot.ownerTaskId <= 0 || now < slot.stagingDeadlineMs) continue;
            try {
                if (query.queryTasksOnDisplay(slot.displayId).isEmpty()) {
                    if (slot.emptySinceMs == 0L) {
                        slot.emptySinceMs = now;
                        continue;
                    }
                    synchronized (vdLock) {
                        if (slots.containsKey(slot.displayId)
                                && shouldReapEmptySlot(System.currentTimeMillis(), slot.stagingDeadlineMs, slot.emptySinceMs)) {
                            releaseSlotLocked(slot);
                        }
                    }
                } else {
                    slot.emptySinceMs = 0L;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    void releaseSlotIfPresent(int displayId) {
        synchronized (vdLock) {
            StageSlot slot = slots.get(displayId);
            if (slot != null) {
                releaseSlotLocked(slot);
            }
        }
    }

    /**
     * Leases the VirtualDisplay's output Surface to an active preview sink
     * (H.264 encoder InputSurface or future direct cross-process Surface).
     */
    SurfaceLease attachPreviewSurface(int displayId, Surface surface) {
        if (displayId <= 0 || surface == null || !surface.isValid()) {
            return null;
        }
        synchronized (vdLock) {
            StageSlot slot = slots.get(displayId);
            if (slot == null || slot.frameHolder.released) {
                return null;
            }
            long seq = ++slot.previewLeaseSeq;
            slot.virtualDisplay.setSurface(surface);
            slot.activePreviewSurface = surface;
            return new SurfaceLease(displayId, surface, seq);
        }
    }

    boolean isLeaseActive(SurfaceLease lease) {
        if (lease == null) return false;
        synchronized (vdLock) {
            StageSlot slot = slots.get(lease.displayId);
            return slot != null && !slot.frameHolder.released && slot.previewLeaseSeq == lease.seq;
        }
    }

    void detachPreviewSurface(SurfaceLease lease) {
        if (lease == null) return;
        synchronized (vdLock) {
            StageSlot slot = slots.get(lease.displayId);
            if (slot != null && !slot.frameHolder.released && slot.previewLeaseSeq == lease.seq) {
                try {
                    slot.virtualDisplay.setSurface(slot.imageReader.getSurface());
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to restore ImageReader surface on D#" + lease.displayId + ": " + t.getMessage());
                }
                slot.activePreviewSurface = null;
            }
        }
    }

    void releaseAll() {
        synchronized (vdLock) {
            for (StageSlot slot : new ArrayList<>(slots.values())) {
                releaseSlotLocked(slot);
            }
            slots.clear();
        }
    }

    void shutdown() {
        releaseAll();
        frameThread.quitSafely();
    }

    static int buildVirtualDisplayFlags(int sdkInt) {
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | (1 << 6)   // SUPPORTS_TOUCH
                | (1 << 7)   // ROTATES_WITH_CONTENT
                | (1 << 10); // TRUSTED
        if (sdkInt >= 31) {
            flags |= (1 << 11) // OWN_DISPLAY_GROUP
                    | (1 << 12); // ALWAYS_UNLOCKED
        }
        if (sdkInt >= 33) {
            flags |= (1 << 14) // OWN_FOCUS
                    | (1 << 16); // STEAL_TOP_FOCUS_DISABLED
        }
        return flags;
    }

    static final class DisplayGeometry {
        final int logicalWidth;
        final int logicalHeight;
        final int rotation;

        DisplayGeometry(int logicalWidth, int logicalHeight, int rotation) {
            this.logicalWidth = logicalWidth;
            this.logicalHeight = logicalHeight;
            this.rotation = rotation;
        }
    }

    DisplayGeometry queryDisplayGeometry(StageSlot slot) {
        if (slot == null) {
            return new DisplayGeometry(0, 0, 0);
        }
        int w = slot.width;
        int h = slot.height;
        int rot = 0;
        try {
            android.view.Display display = slot.virtualDisplay.getDisplay();
            if (display != null) {
                Class<?> diClass = Class.forName("android.view.DisplayInfo");
                Object info = diClass.getConstructor().newInstance();
                display.getClass().getMethod("getDisplayInfo", diClass).invoke(display, info);
                int lw = diClass.getField("logicalWidth").getInt(info);
                int lh = diClass.getField("logicalHeight").getInt(info);
                int r = diClass.getField("rotation").getInt(info) & 3;
                if (lw > 0 && lh > 0) {
                    w = lw;
                    h = lh;
                    rot = r;
                }
            }
        } catch (Throwable ignored) {
        }
        return new DisplayGeometry(w, h, rot);
    }

    int toggleDisplayRotation(int displayId) {
        StageSlot slot = findSlotByDisplayId(displayId);
        if (slot == null || slot.frameHolder.released) {
            return -1;
        }
        DisplayGeometry geo = queryDisplayGeometry(slot);
        int nextRot = (geo.rotation == 0) ? 1 : 0;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "window");
            if (binder == null) return -1;
            Class<?> stubClass = Class.forName("android.view.IWindowManager$Stub");
            Object wm = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (wm == null) return -1;
            try {
                Method freeze3 = wm.getClass().getMethod("freezeDisplayRotation", int.class, int.class, String.class);
                freeze3.invoke(wm, displayId, nextRot, "VirtualStage");
                return nextRot;
            } catch (NoSuchMethodException e) {
                Method freeze2 = wm.getClass().getMethod("freezeDisplayRotation", int.class, int.class);
                freeze2.invoke(wm, displayId, nextRot);
                return nextRot;
            }
        } catch (Throwable t) {
            Log.w(TAG, "toggleDisplayRotation D#" + displayId + " failed: " + t.getMessage());
            return -1;
        }
    }

    @SuppressLint("WrongConstant")
    private StageSlot createSlotLocked(int w, int h, int dpi) {
        long seq = slotSeq.incrementAndGet();
        ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
        AtomicLong slotFrames = new AtomicLong(0L);
        AtomicLong slotLastMs = new AtomicLong(0L);
        FrameHolder frameHolder = new FrameHolder();
        reader.setOnImageAvailableListener(r -> {
            synchronized (frameHolder.lock) {
                if (frameHolder.released) {
                    try (Image ignored = r.acquireLatestImage()) {
                    } catch (Throwable ignored2) {
                    }
                    return;
                }
                Image next = null;
                try {
                    next = r.acquireLatestImage();
                } catch (Throwable t) {
                    if (frameHolder.heldImage != null) {
                        try { frameHolder.heldImage.close(); } catch (Throwable ignored) {}
                        frameHolder.heldImage = null;
                    }
                    try {
                        next = r.acquireLatestImage();
                    } catch (Throwable ignored) {
                    }
                }
                if (next != null) {
                    if (frameHolder.heldImage != null) {
                        try { frameHolder.heldImage.close(); } catch (Throwable ignored) {}
                    }
                    frameHolder.heldImage = next;
                    long now = System.currentTimeMillis();
                    long slotSeqNum = slotFrames.incrementAndGet();
                    frameHolder.heldFrameSeq = slotSeqNum;
                    slotLastMs.set(now);
                    totalFrameCount.incrementAndGet();
                    lastFrameMs.set(now);
                    frameHolder.lock.notifyAll();
                }
            }
        }, frameHandler);

        int flags = buildVirtualDisplayFlags(Build.VERSION.SDK_INT);
        VirtualDisplay.Callback callback = new VirtualDisplay.Callback() {
            @Override public void onPaused() { Log.i(TAG, "VirtualDisplay #" + seq + " paused"); }
            @Override public void onResumed() { Log.i(TAG, "VirtualDisplay #" + seq + " resumed"); }
            @Override public void onStopped() { Log.i(TAG, "VirtualDisplay #" + seq + " stopped"); }
        };

        VirtualDisplay vd;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            VirtualDisplayConfig.Builder builder = new VirtualDisplayConfig.Builder("VirtualStage-" + seq, w, h, dpi)
                    .setFlags(flags)
                    .setSurface(reader.getSurface());
            try {
                VirtualDisplayConfig.Builder.class
                        .getMethod("setIgnoreActivitySizeRestrictions", boolean.class)
                        .invoke(builder, true);
            } catch (Throwable ignored) {
            }
            vd = displayManager.createVirtualDisplay(builder.build(), frameHandler, callback);
        } else {
            vd = displayManager.createVirtualDisplay(
                    "VirtualStage-" + seq,
                    w,
                    h,
                    dpi,
                    reader.getSurface(),
                    flags,
                    callback,
                    frameHandler
            );
        }
        int id = vd.getDisplay().getDisplayId();
        PowerManager.WakeLock displayWakeLock = acquireDisplayWakeLockIfIsolated(vd.getDisplay());
        StageSlot slot = new StageSlot(id, vd, reader, frameHolder, displayWakeLock, w, h, dpi, slotFrames, slotLastMs);
        slots.put(id, slot);
        Log.i(TAG, "Created VirtualDisplay slot #" + seq + " id=" + id + " (" + w + "x" + h + "@" + dpi + ") dispWL=" + (displayWakeLock != null));
        return slot;
    }

    @SuppressWarnings("deprecation")
    private PowerManager.WakeLock acquireDisplayWakeLockIfIsolated(android.view.Display display) {
        if (powerManager == null || display == null) return null;
        try {
            Class<?> diClass = Class.forName("android.view.DisplayInfo");
            Object info = diClass.getConstructor().newInstance();
            display.getClass().getMethod("getDisplayInfo", diClass).invoke(display, info);
            int groupId = diClass.getField("displayGroupId").getInt(info);
            if (groupId <= 0) {
                Log.i(TAG, "Display " + display.getDisplayId() + " shares group 0, skipping screen wakeLock");
                return null;
            }
            Method newWl = PowerManager.class.getMethod("newWakeLock", int.class, String.class, int.class);
            PowerManager.WakeLock wl = (PowerManager.WakeLock) newWl.invoke(
                    powerManager,
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                    "VirtualStage:VD-" + display.getDisplayId(),
                    display.getDisplayId()
            );
            if (wl != null) {
                wl.setReferenceCounted(false);
                wl.acquire();
            }
            return wl;
        } catch (Throwable t) {
            Log.w(TAG, "Per-display wakeLock unavailable: " + t.getMessage());
            return null;
        }
    }

    private void releaseSlotLocked(StageSlot slot) {
        slots.remove(slot.displayId);
        slot.activePreviewSurface = null;
        synchronized (slot.frameHolder.lock) {
            slot.frameHolder.released = true;
            if (slot.frameHolder.heldImage != null) {
                try { slot.frameHolder.heldImage.close(); } catch (Throwable ignored) {}
                slot.frameHolder.heldImage = null;
            }
            slot.frameHolder.lock.notifyAll();
        }
        if (slot.displayWakeLock != null) {
            try {
                if (slot.displayWakeLock.isHeld()) slot.displayWakeLock.release();
            } catch (Throwable ignored) {}
        }
        try { slot.virtualDisplay.release(); } catch (Throwable ignored) {}
        try { slot.imageReader.close(); } catch (Throwable ignored) {}
        Log.i(TAG, "Released VirtualDisplay id=" + slot.displayId);
    }

    static final class FrameHolder {
        final Object lock = new Object();
        Image heldImage = null;
        long heldFrameSeq = 0L;
        volatile boolean released = false;
    }

    static final class SurfaceLease {
        final int displayId;
        final Surface surface;
        final long seq;

        SurfaceLease(int displayId, Surface surface, long seq) {
            this.displayId = displayId;
            this.surface = surface;
            this.seq = seq;
        }
    }

    static final class StageSlot {
        final int displayId;
        final VirtualDisplay virtualDisplay;
        final ImageReader imageReader;
        final FrameHolder frameHolder;
        final PowerManager.WakeLock displayWakeLock;
        final int width;
        final int height;
        final int dpi;
        final AtomicLong frameCount;
        final AtomicLong lastFrameMs;
        volatile int ownerTaskId = -1;
        volatile long stagingDeadlineMs = 0L;
        volatile long emptySinceMs = 0L;
        Surface activePreviewSurface = null;
        long previewLeaseSeq = 0L;

        StageSlot(int displayId, VirtualDisplay virtualDisplay, ImageReader imageReader,
                  FrameHolder frameHolder, PowerManager.WakeLock displayWakeLock,
                  int width, int height, int dpi, AtomicLong frameCount, AtomicLong lastFrameMs) {
            this.displayId = displayId;
            this.virtualDisplay = virtualDisplay;
            this.imageReader = imageReader;
            this.frameHolder = frameHolder;
            this.displayWakeLock = displayWakeLock;
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.frameCount = frameCount;
            this.lastFrameMs = lastFrameMs;
        }
    }
}
