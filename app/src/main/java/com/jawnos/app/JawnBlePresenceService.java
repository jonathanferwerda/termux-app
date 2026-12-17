package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.content.ContextCompat;

import com.jawnos.R;

import org.json.JSONArray;

/**
 * The process anchor for {@link JawnBlePresence}: a connected-device foreground
 * service that owns one scanner for as long as presence is wanted.
 *
 * It is deliberately separate from {@link JawnBleService}: the NUS bridge's
 * GATT links keep their own life, and stopping presence never touches a watch
 * link (and the other way round). START and STOP come from the device bridge's
 * {@code ble.presence_start}/{@code ble.presence_stop} verbs; a process that is
 * killed is restarted sticky and re-reads its filters from preferences.
 *
 * Battery: no wake lock and no timer of its own. The scan's duty cycle is the
 * controller's low-power window (or balanced when the caller asked), and the
 * callback reports each radio at most once a minute.
 */
public class JawnBlePresenceService extends Service {

    public static final String ACTION_START = "com.jawnos.app.action.JAWN_BLE_PRESENCE_START";
    public static final String ACTION_STOP = "com.jawnos.app.action.JAWN_BLE_PRESENCE_STOP";
    public static final String EXTRA_FILTERS = "filters";
    public static final String EXTRA_LOW_POWER = "low_power";

    private static final String CHANNEL_ID = "jawn-ble-presence";
    private static final int NOTIFICATION_ID = 4203;
    private static final int NOTICE_ID = 4204;

    private JawnBlePresence presence;
    private boolean foregroundReady;

    /**
     * Ask for the scan (from the bridge or the dashboard). Returns false, and
     * starts nothing, when no filter can restrict the scan: an always-on scan
     * that matches every advertiser is refused as
     * {@link JawnBlePresence#ERROR_FILTERS_REQUIRED}.
     */
    public static boolean start(Context context, String filtersJson, boolean lowPower) {
        JSONArray filters;
        try {
            filters = JawnBlePresence.normalizeFilters(
                    filtersJson == null || filtersJson.isEmpty()
                            ? new JSONArray() : new JSONArray(filtersJson));
        } catch (Exception e) {
            JawnBlePresence.rememberError(context, String.valueOf(e.getMessage()));
            JawnLog.append("ble presence: refused a scan: " + e.getMessage());
            return false;
        }
        if (!JawnBlePresence.hasUsableFilter(filters)) {
            JawnBlePresence.rememberError(context, JawnBlePresence.ERROR_FILTERS_REQUIRED);
            JawnLog.append("ble presence: refused a scan with no usable filter");
            return false;
        }
        Intent intent = new Intent(context, JawnBlePresenceService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_FILTERS, filters.toString())
                .putExtra(EXTRA_LOW_POWER, lowPower);
        ContextCompat.startForegroundService(context, intent);
        return true;
    }

    /** Stop the scan and the service. */
    public static void stop(Context context) {
        Intent intent = new Intent(context, JawnBlePresenceService.class);
        if (JawnBlePresence.isScanning()) {
            // It is running: let the service put its own scan down.
            intent.setAction(ACTION_STOP);
            ContextCompat.startForegroundService(context, intent);
        } else {
            // Nothing is scanning. Destroying an idle instance is enough, and
            // it avoids a foreground notification that would only flash.
            try { context.stopService(intent); } catch (Throwable ignored) { }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        presence = new JawnBlePresence(this);
        foregroundReady = startForegroundCompat();
        if (!foregroundReady) {
            // Without the foreground claim the platform would kill the process
            // within seconds; stop on our own terms instead.
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foregroundReady) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            presence.stop();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        // The service is already foreground above, so a refusal is a sentence
        // in the shade, not a crash and not a silence.
        String problem = JawnBlePresence.precheck(this);
        if (problem != null) {
            notice(problem);
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        JSONArray filters;
        try {
            String raw = intent == null ? null : intent.getStringExtra(EXTRA_FILTERS);
            filters = raw == null || raw.isEmpty()
                    ? JawnBlePresence.readFilters(this)
                    : new JSONArray(raw);
        } catch (Throwable t) {
            filters = JawnBlePresence.readFilters(this);
        }
        boolean lowPower = intent == null || intent.getBooleanExtra(EXTRA_LOW_POWER, true);
        if (!presence.start(filters, lowPower)) {
            String error = JawnBlePresence.lastError(this);
            notice(error.isEmpty()
                    ? "Presence scanning could not start."
                    : JawnBlePresence.describeError(error));
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (presence != null) presence.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- notification ----------------------------------------------------

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "JawnOS presence", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Watching for nearby Bluetooth devices");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("JawnOS presence")
                .setContentText(text)
                .setSmallIcon(R.drawable.jawn_logo)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private boolean startForegroundCompat() {
        Notification n = notification("Watching for nearby Bluetooth devices");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            return true;
        } catch (Throwable t) {
            JawnLog.append("ble presence: could not start the foreground service: " + t);
            return false;
        }
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) { }
    }

    /** A one-shot sentence where the person can read it. */
    private void notice(String sentence) {
        JawnLog.append("ble presence: " + sentence);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("JawnOS presence")
                    .setContentText(sentence)
                    .setSmallIcon(R.drawable.jawn_logo)
                    .setAutoCancel(true)
                    .build();
            nm.notify(NOTICE_ID, n);
        } catch (Throwable t) {
            JawnLog.append("ble presence: could not show the notice: " + t);
        }
    }
}
