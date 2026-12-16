package com.jawnos.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * The M1 answer to termux-notification-list. Android only lets an app read the
 * notification shade through this service and only after the person grants
 * "Notification access" in Settings; without the grant the service never
 * connects and subs::device_call falls back to the termux command.
 *
 * One instance is published here so DeviceService (same process, same uid) can
 * ask for the active notifications without a second binder hop.
 */
public class JawnNotificationListener extends NotificationListenerService {

    private static final String OWN_PACKAGE = "com.jawnos";
    private static final long PUSH_DEBOUNCE_MS = 1500L;

    private static volatile JawnNotificationListener instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable pushCheck = new Runnable() {
        @Override public void run() {
            Context app = getApplicationContext();
            if (app != null) JawnPhoneBridge.notifyHouse(app, "notification");
        }
    };

    @Override
    public void onListenerConnected() {
        instance = this;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (OWN_PACKAGE.equals(sbn.getPackageName())) return;
        // Coalesce a burst of posts into one house check just after it settles.
        main.removeCallbacks(pushCheck);
        main.postDelayed(pushCheck, PUSH_DEBOUNCE_MS);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn,
                                     NotificationListenerService.RankingMap rankingMap) {
        onNotificationPosted(sbn);
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(pushCheck);
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** Null when the person has not granted notification access. */
    public static StatusBarNotification[] active() {
        JawnNotificationListener service = instance;
        if (service == null) return null;
        try {
            return service.getActiveNotifications();
        } catch (Throwable t) {
            return null;
        }
    }
}
