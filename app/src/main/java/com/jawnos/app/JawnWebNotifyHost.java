package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;

/**
 * The Java host that posts one notice the web engine asked for, through the
 * same path an app's own notification takes: JawnNotify's app channel, group
 * and small icon, the JawnWebGuard destination gate and JawnNotifyReceiver's
 * content intent. Everything the engine sends was already validated and
 * length-capped on the Rust side (notify.rs); the shell applies the same
 * rules again rather than trusting the boundary.
 */
final class JawnWebNotifyHost implements JawnWebEngine.NotifyHost {

    private final Context context;

    JawnWebNotifyHost(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public boolean post(String title, String body, String app, String tag, int flags,
                        String url) {
        try {
            boolean silent = (flags & 1) != 0;
            boolean ongoing = (flags & 2) != 0;
            String appKey = JawnNotify.appKey(app);
            String appLabel = JawnNotify.label(app, null);
            int icon = JawnNotify.smallIcon(context, app);
            String channelId = JawnNotify.channel(context, appKey, appLabel, silent);
            String group = JawnNotify.groupFor(appKey);
            String notifyTag = tag == null || tag.isEmpty()
                ? String.valueOf(System.currentTimeMillis()) : tag;
            int id = notifyTag.hashCode() & 0x7fffffff;

            NotificationManager nm =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;

            String destination = JawnWebIntent.houseDestination(url) ? url : "";
            // The app's own gate is the second check: a notice that names an
            // app opens that app; a notice without one opens the WebView only
            // for a house URL (the same rule JawnNotifyReceiver applies).
            Intent open;
            if (app != null && !app.isEmpty()) {
                open = new Intent(context, JawnAppActivity.class);
                open.putExtra(JawnAppActivity.EXTRA_APP, app);
            } else {
                open = new Intent(context, JawnWebViewActivity.class);
                if (!destination.isEmpty()) {
                    open.putExtra(JawnWebViewActivity.EXTRA_URL, destination);
                }
            }
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                | (android.os.Build.VERSION.SDK_INT >= 23
                    ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
            android.app.PendingIntent contentIntent =
                android.app.PendingIntent.getActivity(context, id, open, piFlags);

            Notification.Builder builder = new Notification.Builder(context, channelId);
            builder.setContentTitle(title == null || title.isEmpty() ? "JawnOS" : title)
                   .setContentText(body == null ? "" : body)
                   .setSmallIcon(icon)
                   .setContentIntent(contentIntent);
            if (ongoing) {
                builder.setOngoing(true);
                builder.setAutoCancel(false);
            } else {
                builder.setAutoCancel(true);
            }
            if (!group.isEmpty()) {
                builder.setGroup(group);
                builder.setDeleteIntent(JawnNotify.pruneIntent(context, group, notifyTag));
            }
            if (silent) builder.setOnlyAlertOnce(true);
            nm.notify(notifyTag, id, builder.build());
            if (!group.isEmpty()) {
                JawnNotify.refreshSummary(context, app, appLabel, channelId, group, icon, 0,
                    notifyTag);
            }
            return true;
        } catch (Throwable t) {
            JawnLog.append("web engine notice failed: " + t);
            return false;
        }
    }
}
