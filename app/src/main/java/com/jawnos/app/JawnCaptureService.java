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
    private static final int NOTIFICATION_ID = 0x4A43;

    private static volatile Context appContext;

    /** Start the mediaProjection FGS. Returns false when it could not be
     *  started (caller must then fail the capture, not proceed). */
    public static boolean start(Context context) {
        if (context == null) { return false; }
        try {
            appContext = context.getApplicationContext();
            Intent intent = new Intent(appContext, JawnCaptureService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                appContext.startForegroundService(intent);
            } else {
                appContext.startService(intent);
            }
            return true;
        } catch (Throwable t) {
            JawnLog.append("screen capture: mediaProjection FGS start failed: " + t);
            return false;
        }
    }

    /** Stop the FGS (stopping it also ends any live projection). */
    public static void stopAny() {
        Context ctx = appContext;
        appContext = null;
        if (ctx == null) { return; }
        try { ctx.stopService(new Intent(ctx, JawnCaptureService.class)); }
        catch (Throwable ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "jawn looking", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("jawn is capturing the circled area");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, JawnDashboardActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("jawn")
                .setContentText("looking at the circled area")
                .setSmallIcon(com.jawnos.R.drawable.ic_service_notification)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(open)
                .build();
            // Typed startForeground is API 29+; this service is only
            // started on API 34+, where the mediaProjection type exists.
            startForeground(NOTIFICATION_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            JawnLog.append("screen capture: mediaProjection FGS running");
        } catch (Throwable t) {
            JawnLog.append("screen capture: mediaProjection FGS failed: " + t);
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
        JawnLog.append("screen capture: mediaProjection FGS stopped");
        super.onDestroy();
    }
}
