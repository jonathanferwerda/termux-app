package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The foreground service Android 14+ requires behind a MediaProjection:
 * since API 34, getMediaProjection()/createVirtualDisplay() throw a
 * SecurityException unless a foreground service of type mediaProjection
 * is already running (verified on the S24 FE: "Media projections require
 * a foreground service of type
 * ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION").
 *
 * Lifecycle: JawnScreenCapture starts this service the moment consent
 * arrives and stops it when the cached projection is released or dies.
 * The consent must come first (the intent result is what authorizes the
 * type), so the service is started from onPermissionResult, never
 * speculatively. Only started on API 34+; older systems capture without
 * it.
 */
public final class JawnCaptureService extends Service {

    private static final String CHANNEL_ID = "jawn_capture";
    /* A playback session gets its own channel and wording: the same
       mediaProjection service, but the person is being heard, not looked at. */
    private static final String CHANNEL_PLAYBACK = "jawn_playback";
    private static final int NOTIFICATION_ID = 0x4A43;

    private static volatile Context appContext;
    /* startForegroundService() is asynchronous: the service's onCreate
       (and startForeground) runs later on the main thread, while the
       consent activity's onActivityResult returns immediately. The
       projection may only be touched once the FGS is actually in the
       foreground, so start() arms this latch and the grant path awaits
       it off the main thread. */
    private static volatile CountDownLatch readyLatch;
    private static volatile boolean foregroundReady;
    /* True when the running FGS belongs to a playback capture; stopPlayback()
       then leaves a screen capture's service alone. */
    private static volatile boolean playbackOwner;

    /** Start the mediaProjection FGS. Returns false when it could not be
     *  started (caller must then fail the capture, not proceed). */
    public static boolean start(Context context) {
        return start(context, false);
    }

    /** Start the same FGS for a playback capture: the notification says the
     *  phone's media is being heard, and stopPlayback() only ends this one. */
    public static boolean start(Context context, boolean playback) {
        if (context == null) { return false; }
        /* An FGS already in the foreground (a screen capture, or an earlier
           playback session) needs no second startForeground: it would reset
           the latch and never count it down. Only the owner moves. */
        if (foregroundReady) {
            appContext = context.getApplicationContext();
            playbackOwner = playback;
            return true;
        }
        try {
            appContext = context.getApplicationContext();
            playbackOwner = playback;
            foregroundReady = false;
            readyLatch = new CountDownLatch(1);
            Intent intent = new Intent(appContext, JawnCaptureService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                appContext.startForegroundService(intent);
            } else {
                appContext.startService(intent);
            }
            return true;
        } catch (Throwable t) {
            JawnLog.append("screen capture: mediaProjection FGS start failed: " + t);
            CountDownLatch l = readyLatch;
            if (l != null) { l.countDown(); }
            return false;
        }
    }

    /** Wait (off the main thread) until startForeground has completed.
     *  True when the FGS is in the foreground and the projection is safe
     *  to open. */
    public static boolean awaitReady(long timeoutMs) {
        CountDownLatch l = readyLatch;
        if (l == null) { return false; }
        try {
            if (!l.await(timeoutMs, TimeUnit.MILLISECONDS)) { return false; }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return foregroundReady;
    }

    /** True while this service is actually in the foreground. */
    public static boolean isForeground() {
        return foregroundReady;
    }

    /** Stop the FGS (stopping it also ends any live projection). */
    public static void stopAny() {
        stop();
    }

    /** Stop the FGS only when a playback capture owns it, so a screen
     *  capture's release does not end a live playback session. */
    public static void stopPlayback() {
        if (playbackOwner) { stop(); }
    }

    private static void stop() {
        Context ctx = appContext;
        appContext = null;
        playbackOwner = false;
        foregroundReady = false;
        if (ctx == null) { return; }
        try { ctx.stopService(new Intent(ctx, JawnCaptureService.class)); }
        catch (Throwable ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            boolean playback = playbackOwner;
            String channel = playback ? CHANNEL_PLAYBACK : CHANNEL_ID;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(channel) == null) {
                NotificationChannel ch = new NotificationChannel(
                    channel, playback ? "jawn listening" : "jawn looking",
                    NotificationManager.IMPORTANCE_LOW);
                ch.setDescription(playback
                    ? "jawn is listening to this phone's media"
                    : "jawn is capturing the circled area");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, JawnDashboardActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, channel)
                .setContentTitle("jawn")
                .setContentText(playback
                    ? "listening to this phone's media"
                    : "looking at the circled area")
                .setSmallIcon(com.jawnos.R.drawable.ic_service_notification)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(open)
                .build();
            // Typed startForeground is API 29+; this service is only
            // started on API 34+, where the mediaProjection type exists.
            startForeground(NOTIFICATION_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            foregroundReady = true;
            JawnLog.append("screen capture: mediaProjection FGS running");
        } catch (Throwable t) {
            JawnLog.append("screen capture: mediaProjection FGS failed: " + t);
            foregroundReady = false;
        } finally {
            CountDownLatch l = readyLatch;
            if (l != null) { l.countDown(); }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        foregroundReady = false;
        playbackOwner = false;
        JawnLog.append("screen capture: mediaProjection FGS stopped");
        super.onDestroy();
    }
}
