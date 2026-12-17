package com.jawnos.app;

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
 *
 * This service stays the passive half. Every posted notification is handed to
 * {@link JawnNotificationPolicy}, which owns the debounced house cue
 * and the optional quiet policy; the listener supplies the two things only a
 * connected listener can do - the active set and snoozeNotification.
 */
public class JawnNotificationListener extends NotificationListenerService {

    private static final String OWN_PACKAGE = "com.jawnos";

    private static volatile JawnNotificationListener instance;

    @Override
    public void onListenerConnected() {
        instance = this;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        onNotificationPosted(sbn, null);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn,
                                     NotificationListenerService.RankingMap rankingMap) {
        if (sbn == null) return;
        if (OWN_PACKAGE.equals(sbn.getPackageName())) return;
        JawnNotificationPolicy.onPosted(this, sbn, rankingMap);
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
    }

    @Override
    public void onDestroy() {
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

    /** The active set for the assistant's sweep; null when not connected. */
    StatusBarNotification[] activeSnapshot() {
        try {
            return getActiveNotifications();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Snooze one notification by key. False when the platform refuses (not
     * connected, key already gone), so the caller counts only real work.
     */
    boolean snoozeKey(String key, long millis) {
        if (key == null || key.isEmpty()) return false;
        try {
            snoozeNotification(key, millis);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
