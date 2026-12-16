package com.jawnos.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One-frame screen capture through MediaProjection: the real-screen
 * counterpart to the WebView.draw snapshot in JawnCompanionOverlay
 * (circleSnapshotBase64), which can only see the manager page itself.
 * Each call asks the user for consent (through
 * JawnCapturePermissionActivity), takes one frame, and then ends the
 * projection (and on API 34+ the mediaProjection foreground service it
 * needed) — one capture, one consent.
 *
 * Contract: capture() invokes the callback exactly once, always on the
 * main thread, with a Bitmap the caller owns (and must recycle) or with
 * null when capture was denied, cancelled, timed out, or impossible.
 * Only one capture may be in flight at a time; a concurrent call is
 * answered at once with null (posted to the main thread).
 *
 * Honest v1 limitations:
 * - Foreground-activity-driven. On API 34+ the grant flow starts
 *   JawnCaptureService (foregroundServiceType="mediaProjection") the
 *   moment consent arrives and keeps it while the projection is cached;
 *   without it, getMediaProjection throws SecurityException (verified
 *   on the S24 FE). From a background service or receiver the consent
 *   trampoline may still fail, and the callback gets null.
 * - Android 14 (API 34) tightened MediaProjection consent: the user now
 *   picks whole-screen / single-app / single-window, consent is expected
 *   per capture session rather than forever. This class registers the
 *   projection callback before any virtual display is created, releases
 *   the projection after each frame, and clears all state from onStop().
 * - The default whole-screen consent intent is used
 *   (createScreenCaptureIntent()); the Android 14 user-choice config
 *   (MediaProjectionConfig.createConfigForUserChoice) is not used in v1.
 * - Secure / DRM surfaces (FLAG_SECURE) come back black or never arrive,
 *   and a locked or asleep device may produce no frame at all; both end
 *   as a ~3s timeout and a null callback.
 * - Size and rotation are snapshotted when capture() is called (window
 *   metrics on API 30+, resources displayMetrics below; both already
 *   reflect the current orientation) and re-snapshotted after consent
 *   when the calling activity is still around. A rotation mid-capture
 *   is not handled; the next capture() picks the new size up.
 * - Process death loses both a pending consent and a cached projection;
 *   the next capture() simply asks again.
 *
 * All shared state is static and guarded by LOCK; the capture thread
 * owns its ImageReader/virtual display and is the only place they are
 * closed, so release() racing a capture cannot double-close them.
 */
public final class JawnScreenCapture {

    /** Result sink: called once, on the main thread, with the captured
     *  frame (caller-owned, recycle it) or null on any failure. */
    public interface Callback {
        void onBitmap(Bitmap bitmap);
    }

    private static final int TIMEOUT_MS = 3000;
    private static final int MAX_IMAGES = 2;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /* Cached grant. Non-null between a successful consent and
       release() / the system's onStop. Guarded by LOCK. */
    private static MediaProjection projection;
    private static MediaProjection.Callback projectionCallback;

    /* Consent-phase state: set by capture(), consumed by
       onPermissionResult(). Guarded by LOCK. */
    private static Callback pendingCallback;
    private static Context pendingAppContext;
    private static WeakReference<Activity> pendingActivity;
    private static Metrics pendingMetrics;

    /* The single in-flight capture, if any. Guarded by LOCK. */
    private static CaptureTask activeTask;

    private static final VirtualDisplay.Callback VIRTUAL_DISPLAY_CALLBACK =
        new VirtualDisplay.Callback() {
            @Override public void onResumed() { }
            @Override public void onPaused() { }
            @Override public void onStopped() { }
            /* One frame is taken through the ImageReader listener (or
               the timeout below); the display callbacks only need to
               exist so createVirtualDisplay has somewhere to report. */
        };

    private JawnScreenCapture() { }

    private static final class Metrics {
        int width;
        int height;
        int densityDpi;
        int rotation = Surface.ROTATION_0;
    }

    private static final class CaptureTask {
        final Callback callback;
        final MediaProjection projection;
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean cancelled;
        volatile Bitmap bitmap;
        volatile ImageReader reader;
        volatile VirtualDisplay display;
        boolean finished; /* guarded by synchronized (task) */

        CaptureTask(Callback callback, MediaProjection projection) {
            this.callback = callback;
            this.projection = projection;
        }
    }

    /**
     * Capture one frame of the screen. When a projection is already
     * granted the frame is taken at once (the wait happens off the main
     * thread); otherwise the consent dialog is shown first. The
     * callback is always invoked on the main thread, exactly once,
     * with null when the activity is finishing/destroyed, consent is
     * denied, another capture is in flight, or no frame arrives in
     * time. A null activity or callback is answered the same way
     * (null callback: nothing to answer to, a plain no-op).
     */
    public static void capture(Activity activity, Callback cb) {
        if (cb == null) { return; }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            deliver(cb, null);
            return;
        }
        Metrics metrics = snapshotMetrics(activity);
        if (metrics.width <= 0 || metrics.height <= 0) {
            JawnLog.append("screen capture: no usable display size");
            deliver(cb, null);
            return;
        }
        Context appContext = activity.getApplicationContext();
        MediaProjection reusable = null;
        boolean busy = false;
        synchronized (LOCK) {
            if (pendingCallback != null || activeTask != null) {
                busy = true;
            } else {
                pendingCallback = cb;
                pendingAppContext = appContext;
                pendingActivity = new WeakReference<Activity>(activity);
                pendingMetrics = metrics;
                reusable = projection;
            }
        }
        if (busy) {
            JawnLog.append("screen capture: another capture is in flight");
            deliver(cb, null);
            return;
        }
        if (reusable != null) {
            startCapture(reusable, metrics, cb);
            return;
        }
        /* No grant yet: the translucent permission activity owns the
           consent round-trip and hands the answer to
           onPermissionResult(), which starts the capture. */
        if (!JawnCapturePermissionActivity.launch(activity)) {
            boolean owned = false;
            synchronized (LOCK) {
                if (pendingCallback == cb) {
                    clearPendingLocked();
                    owned = true;
                }
            }
            /* Not owned means release() already answered cb with null. */
            if (owned) { deliver(cb, null); }
        }
    }

    /** True while a projection is live (consent given, frame not yet
     *  taken). Because a frame ends its projection, this is only true
     *  during an in-flight capture. */
    public static boolean hasProjection() {
        synchronized (LOCK) {
            return projection != null;
        }
    }

    /**
     * Stop any cached projection (and with it, any virtual display) and
     * cancel a consent wait or in-flight capture, answering its
     * callback with null. Safe to call repeatedly, from any thread;
     * the context parameter is currently unused (kept so call sites can
     * pass their application context without change if a future version
     * needs it) and may be null.
     */
    public static void release(Context context) {
        Callback pending;
        CaptureTask task;
        MediaProjection proj;
        MediaProjection.Callback pcb;
        synchronized (LOCK) {
            pending = pendingCallback;
            clearPendingLocked();
            task = activeTask;
            activeTask = null;
            if (task != null) { task.cancelled = true; }
            proj = projection;
            pcb = projectionCallback;
            projection = null;
            projectionCallback = null;
        }
        if (task != null) { task.done.countDown(); }
        stopProjection(proj, pcb);
        if (Build.VERSION.SDK_INT >= 34) { JawnCaptureService.stopAny(); }
        if (pending != null) { deliver(pending, null); }
        if (proj != null || task != null || pending != null) {
            JawnLog.append("screen capture: released");
        }
    }

    /**
     * Consent result, forwarded by JawnCapturePermissionActivity.
     * Package-private: only that activity calls it. On approval the
     * projection is created, its onStop callback registered (before
     * any virtual display exists, as Android 14 expects), cached for
     * reuse, and the pending capture started off the main thread.
     */
    static void onPermissionResult(int resultCode, Intent data) {
        Callback cb;
        Context appContext;
        WeakReference<Activity> activityRef;
        Metrics metrics;
        synchronized (LOCK) {
            cb = pendingCallback;
            appContext = pendingAppContext;
            activityRef = pendingActivity;
            metrics = pendingMetrics;
        }
        boolean granted = resultCode == Activity.RESULT_OK && data != null;
        if (!granted || cb == null || appContext == null) {
            /* Denied/cancelled, or nobody is waiting any more (release()
               already answered the pending callback): only clear and
               answer when this call still owns the pending slot. A
               granted token with no waiter is simply dropped; the
               next capture() will ask again. */
            boolean owned = false;
            synchronized (LOCK) {
                if (pendingCallback == cb) {
                    clearPendingLocked();
                    owned = cb != null;
                }
            }
            if (owned) {
                JawnLog.append("screen capture: consent denied or cancelled");
                deliver(cb, null);
            } else if (granted) {
                JawnLog.append("screen capture: consent arrived with no waiter");
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 34) {
            /* Android 14+: a mediaProjection foreground service must be
               IN THE FOREGROUND before the projection is touched, or
               getMediaProjection throws SecurityException (verified on
               the S24 FE). Consent has arrived, which is exactly when
               the type may start. startForegroundService is async, so
               wait for the service's startForeground off the main
               thread, then continue the grant on the main thread. */
            if (!JawnCaptureService.start(appContext)) {
                failPending(cb);
                return;
            }
            final Callback fcb = cb;
            final Context fctx = appContext;
            final WeakReference<Activity> fref = activityRef;
            final Metrics fmetrics = metrics;
            final int fres = resultCode;
            final Intent fdata = data;
            Thread waiter = new Thread(new Runnable() {
                @Override public void run() {
                    final boolean ready = JawnCaptureService.awaitReady(4000L);
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (!ready) {
                                JawnLog.append("screen capture: mediaProjection FGS never became foreground");
                                JawnCaptureService.stopAny();
                                failPending(fcb);
                                return;
                            }
                            completeGrant(fres, fdata, fcb, fctx, fref, fmetrics);
                        }
                    });
                }
            }, "JawnCaptureFgsWait");
            waiter.start();
            return;
        }
        completeGrant(resultCode, data, cb, appContext, activityRef, metrics);
    }

    /* Clear the pending slot (when this callback still owns it) and
       answer null. Used by every failure path after consent. */
    private static void failPending(Callback cb) {
        boolean owned = false;
        synchronized (LOCK) {
            if (pendingCallback == cb) {
                clearPendingLocked();
                owned = true;
            }
        }
        /* Not owned means release() already answered cb with null. */
        if (owned) { deliver(cb, null); }
    }

    /* The grant half of onPermissionResult, on the main thread once the
       FGS (if any) is in the foreground. */
    private static void completeGrant(int resultCode, Intent data, Callback cb,
                                      Context appContext,
                                      WeakReference<Activity> activityRef,
                                      Metrics metrics) {
        boolean stillPending;
        synchronized (LOCK) { stillPending = pendingCallback == cb; }
        if (!stillPending) {
            /* release() raced the consent and already answered cb with
               null; do not resurrect a released capture. */
            JawnLog.append("screen capture: consent raced release; dropped");
            return;
        }
        /* The screen may have rotated under the consent dialog:
           re-snapshot from the calling activity when it is still there. */
        Activity activity = activityRef == null ? null : activityRef.get();
        if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            Metrics fresh = snapshotMetrics(activity);
            if (fresh.width > 0 && fresh.height > 0) { metrics = fresh; }
        }
        MediaProjection proj;
        MediaProjection.Callback pcb;
        try {
            MediaProjectionManager manager = (MediaProjectionManager)
                appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) { throw new IllegalStateException("no projection manager"); }
            proj = manager.getMediaProjection(resultCode, data);
            if (proj == null) { throw new IllegalStateException("no projection granted"); }
            pcb = newProjectionCallback();
            proj.registerCallback(pcb, MAIN);
        } catch (Throwable t) {
            JawnLog.append("screen capture: consent unusable: " + t);
            JawnCaptureService.stopAny();
            failPending(cb);
            return;
        }
        boolean raced = false;
        synchronized (LOCK) {
            if (pendingCallback != cb) {
                /* release() raced the consent and already answered cb
                   with null; do not resurrect a released capture. */
                raced = true;
            } else {
                projection = proj;
                projectionCallback = pcb;
            }
        }
        if (raced) {
            stopProjection(proj, pcb);
            JawnCaptureService.stopAny();
            JawnLog.append("screen capture: consent raced release; dropped");
            return;
        }
        startCapture(proj, metrics, cb);
    }

    private static void clearPendingLocked() {
        pendingCallback = null;
        pendingAppContext = null;
        pendingActivity = null;
        pendingMetrics = null;
    }

    private static MediaProjection.Callback newProjectionCallback() {
        return new MediaProjection.Callback() {
            @Override public void onStop() {
                handleProjectionStop(this);
            }
        };
    }

    /* The system stopped our projection (revoked, its virtual display
       died, or its single use is spent): forget it so the next capture
       re-asks, and wake any in-flight capture to answer null. Identity
       check first: a stale callback must not clear a newer grant. */
    private static void handleProjectionStop(MediaProjection.Callback self) {
        CaptureTask task = null;
        synchronized (LOCK) {
            if (projectionCallback != self) { return; }
            projection = null;
            projectionCallback = null;
            task = activeTask;
            activeTask = null;
            if (task != null) { task.cancelled = true; }
        }
        JawnLog.append("screen capture: projection stopped by the system");
        if (task != null) { task.done.countDown(); }
        if (Build.VERSION.SDK_INT >= 34) { JawnCaptureService.stopAny(); }
    }

    private static void stopProjection(MediaProjection proj, MediaProjection.Callback pcb) {
        if (pcb != null && proj != null) {
            try { proj.unregisterCallback(pcb); } catch (Throwable ignored) { }
        }
        if (proj != null) {
            try { proj.stop(); } catch (Throwable ignored) { }
        }
    }

    private static void startCapture(MediaProjection proj, Metrics metrics, Callback cb) {
        CaptureTask task = new CaptureTask(cb, proj);
        synchronized (LOCK) {
            clearPendingLocked();
            activeTask = task;
        }
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                runCapture(task, metrics);
            }
        }, "JawnScreenCapture");
        try {
            thread.start();
        } catch (Throwable t) {
            JawnLog.append("screen capture: could not start capture thread: " + t);
            synchronized (LOCK) {
                if (activeTask == task) { activeTask = null; }
            }
            deliver(cb, null);
        }
    }

    /* Runs on the JawnScreenCapture thread. Owns the ImageReader and
       VirtualDisplay end to end: creates both, waits (via the reader
       listener latch, never on the main thread) for one frame or the
       timeout, then releases display and reader before delivering.
       The projection itself stays cached for reuse unless no virtual
       display could be built at all, which marks the token dead. */
    private static void runCapture(final CaptureTask task, final Metrics metrics) {
        HandlerThread readerThread = new HandlerThread("JawnScreenCaptureReader");
        Handler readerHandler = null;
        boolean vdCreated = false;
        try {
            readerThread.start();
            readerHandler = new Handler(readerThread.getLooper());
            final ImageReader reader = ImageReader.newInstance(
                metrics.width, metrics.height, PixelFormat.RGBA_8888, MAX_IMAGES);
            task.reader = reader;
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader imageReader) {
                    /* A late callback after the frame is already in hand
                       (the reader is being closed by runCapture) must not
                       touch the dead reader — that only logged a noisy
                       "Image is already closed". */
                    if (task.done.getCount() == 0) { return; }
                    Image image = null;
                    Bitmap bmp = null;
                    boolean acquired = false;
                    try {
                        image = imageReader.acquireLatestImage();
                        if (image == null) { return; }
                        acquired = true;
                        bmp = imageToBitmap(image);
                    } catch (Throwable t) {
                        if (task.done.getCount() > 0 && !task.cancelled) {
                            JawnLog.append("screen capture: frame failed: " + t);
                        }
                    } finally {
                        if (image != null) {
                            try { image.close(); } catch (Throwable ignored) { }
                        }
                        if (acquired) {
                            synchronized (task) {
                                if (task.finished) {
                                    if (bmp != null) {
                                        try { bmp.recycle(); } catch (Throwable ignored) { }
                                    }
                                } else {
                                    task.bitmap = bmp;
                                }
                            }
                            task.done.countDown();
                        }
                    }
                }
            }, readerHandler);
            VirtualDisplay vd = task.projection.createVirtualDisplay(
                "jawnos-screen-capture", metrics.width, metrics.height,
                metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), VIRTUAL_DISPLAY_CALLBACK, readerHandler);
            task.display = vd;
            vdCreated = true;
            /* Bounds from window metrics / displayMetrics already carry
               the current orientation; applying the same rotation the
               physical display reports keeps the mirror aligned. */
            try { vd.setRotation(metrics.rotation); } catch (Throwable ignored) { }

            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
            while (!task.cancelled && task.done.getCount() > 0) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) { break; }
                try {
                    task.done.await(Math.min(50L, remainingMs), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (task.done.getCount() > 0 && !task.cancelled) {
                JawnLog.append("screen capture: timed out after " + TIMEOUT_MS + "ms");
            }
        } catch (Throwable t) {
            JawnLog.append("screen capture: failed: " + t);
        } finally {
            try {
                if (task.reader != null) {
                    task.reader.setOnImageAvailableListener(null, readerHandler);
                }
            } catch (Throwable ignored) { }
            try {
                if (task.display != null) { task.display.release(); }
            } catch (Throwable ignored) { }
            try {
                if (task.reader != null) { task.reader.close(); }
            } catch (Throwable ignored) { }
            try { readerThread.quitSafely(); } catch (Throwable ignored) { }

            MediaProjection deadProjection = null;
            MediaProjection.Callback deadCallback = null;
            synchronized (task) { task.finished = true; }
            synchronized (LOCK) {
                if (activeTask == task) { activeTask = null; }
                /* One capture, one consent: end the projection after the
                   frame and stop the mediaProjection FGS with it. Android
                   14+ expects consent per session anyway, and leaving the
                   FGS up would keep a "jawn is capturing" notification on
                   the shade after the look is done. */
                if (projection == task.projection) {
                    deadProjection = projection;
                    deadCallback = projectionCallback;
                    projection = null;
                    projectionCallback = null;
                }
            }
            if (deadProjection != null) {
                stopProjection(deadProjection, deadCallback);
                if (Build.VERSION.SDK_INT >= 34) { JawnCaptureService.stopAny(); }
            }

            Bitmap result;
            synchronized (task) {
                result = task.bitmap;
                task.bitmap = null;
            }
            if (task.cancelled) {
                if (result != null) {
                    try { result.recycle(); } catch (Throwable ignored) { }
                }
                result = null;
            }
            deliver(task.callback, result);
        }
    }

    /* Convert the single RGBA plane to a Bitmap, honouring row padding:
       the buffer's rows may be wider than the image (stride padding),
       so copy into a padded-width bitmap first and crop the padding
       off. Anything that is not a tightly described RGBA_8888 frame is
       refused (null) rather than guessed at. */
    private static Bitmap imageToBitmap(Image image) {
        if (image == null) { return null; }
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length < 1 || planes[0] == null) { return null; }
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        int width = image.getWidth();
        int height = image.getHeight();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        if (buffer == null || width <= 0 || height <= 0
                || pixelStride != 4 || rowStride < width * pixelStride) {
            JawnLog.append("screen capture: unexpected frame geometry "
                + width + "x" + height + " stride " + rowStride + "/" + pixelStride);
            return null;
        }
        int rowPadding = rowStride - width * pixelStride;
        int paddedWidth = width + rowPadding / pixelStride;
        ByteBuffer copy = buffer.duplicate();
        copy.rewind();
        Bitmap bmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
        try {
            bmp.copyPixelsFromBuffer(copy);
            if (rowPadding != 0) {
                Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, width, height);
                if (cropped != bmp) { bmp.recycle(); }
                bmp = cropped;
            }
        } catch (Throwable t) {
            try { bmp.recycle(); } catch (Throwable ignored) { }
            throw t;
        }
        /* A crop rect smaller than the frame (rare for a mirrored
           display) trims the result to what was actually captured. */
        try {
            Rect crop = image.getCropRect();
            if (crop != null && crop.width() > 0 && crop.height() > 0
                    && crop.left >= 0 && crop.top >= 0
                    && crop.right <= bmp.getWidth() && crop.bottom <= bmp.getHeight()
                    && (crop.width() != bmp.getWidth() || crop.height() != bmp.getHeight()
                        || crop.left != 0 || crop.top != 0)) {
                Bitmap trimmed = Bitmap.createBitmap(
                    bmp, crop.left, crop.top, crop.width(), crop.height());
                if (trimmed != bmp) { bmp.recycle(); }
                bmp = trimmed;
            }
        } catch (Throwable ignored) { }
        return bmp;
    }

    /* Orientation-aware size/density/rotation of the display the
       capture should mirror: maximum window metrics on API 30+ (the
       full display even when the calling activity is small or in
       split-screen), resources displayMetrics below that. The
       pre-30 branch uses WindowManager.getDefaultDisplay(), deprecated
       on API 30+ but the only rotation source before it. */
    @SuppressWarnings("deprecation")
    private static Metrics snapshotMetrics(Activity activity) {
        Metrics metrics = new Metrics();
        try {
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            if (dm != null) {
                metrics.width = dm.widthPixels;
                metrics.height = dm.heightPixels;
                metrics.densityDpi = dm.densityDpi;
            }
        } catch (Throwable ignored) { }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowManager wm = activity.getWindowManager();
                if (wm != null) {
                    WindowMetrics windowMetrics = wm.getMaximumWindowMetrics();
                    if (windowMetrics != null && windowMetrics.getBounds() != null) {
                        Rect bounds = windowMetrics.getBounds();
                        if (bounds.width() > 0 && bounds.height() > 0) {
                            metrics.width = bounds.width();
                            metrics.height = bounds.height();
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }
        try {
            Display display;
            if (Build.VERSION.SDK_INT >= 30) {
                display = activity.getDisplay();
            } else {
                WindowManager wm = activity.getWindowManager();
                display = wm == null ? null : wm.getDefaultDisplay();
            }
            metrics.rotation = display == null ? Surface.ROTATION_0 : display.getRotation();
        } catch (Throwable ignored) {
            metrics.rotation = Surface.ROTATION_0;
        }
        if (metrics.densityDpi <= 0) { metrics.densityDpi = DisplayMetrics.DENSITY_DEFAULT; }
        return metrics;
    }

    /* The one delivery path: always posted to the main thread, and a
       throwing callback can neither escape into capture machinery nor
       lose the log line. State is always cleared by the caller before
       this runs, so each callback is delivered exactly once. */
    private static void deliver(final Callback cb, final Bitmap bitmap) {
        if (cb == null) { return; }
        MAIN.post(new Runnable() {
            @Override public void run() {
                try {
                    cb.onBitmap(bitmap);
                } catch (Throwable t) {
                    try { JawnLog.append("screen capture: callback threw: " + t); }
                    catch (Throwable ignored) { }
                }
            }
        });
    }
}
