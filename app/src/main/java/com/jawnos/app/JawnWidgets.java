package com.jawnos.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.service.quicksettings.TileService;

/**
 * The little state the home-screen widgets and the Quick Settings tiles share,
 * and the intents they open.
 *
 * A widget is drawn, and a tile service started, in a process that may have
 * been dead a moment earlier, so neither surface may keep its truth in a
 * field. The status line and the listening flag live in a pref, are written
 * by whoever learns them, and are re-read by every reader - which is what
 * makes the card and the tile right from cold.
 *
 * This is display state only. Nothing here touches the network.
 */
final class JawnWidgets {

    static final String PREFS = "jawn_widgets";
    static final String KEY_STATUS = "jawn_widget_status";
    static final String KEY_LISTENING = "jawn_widget_listening";

    /** What the dashboard says before anything has written a status. */
    static final String FALLBACK_STATUS = "Tap to open";

    /** A status is one line of prose, not a payload; anything longer is cut. */
    static final int MAX_STATUS = 120;

    private JawnWidgets() { }

    static String status(Context context) {
        SharedPreferences prefs = prefs(context);
        String text = prefs == null ? null : prefs.getString(KEY_STATUS, "");
        if (text == null) { return FALLBACK_STATUS; }
        text = text.trim();
        return text.isEmpty() ? FALLBACK_STATUS : text;
    }

    /** Store the status line and redraw the surfaces that show it. */
    static void setStatus(Context context, String status) {
        if (context == null || status == null) { return; }
        String text = status.trim();
        if (text.length() > MAX_STATUS) { text = text.substring(0, MAX_STATUS); }
        SharedPreferences prefs = prefs(context);
        if (prefs == null) { return; }
        if (text.equals(prefs.getString(KEY_STATUS, ""))) { return; }
        prefs.edit().putString(KEY_STATUS, text).apply();
        refresh(context);
    }

    /** Whether the assistant's conversation last reported the mic open. */
    static boolean listening(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs != null && prefs.getBoolean(KEY_LISTENING, false);
    }

    /** Record the mic state and tell the panel to re-ask the listen tile. */
    static void setListening(Context context, boolean on) {
        if (context == null) { return; }
        Context app = context.getApplicationContext();
        if (app == null) { app = context; }
        SharedPreferences prefs = prefs(app);
        if (prefs == null || prefs.getBoolean(KEY_LISTENING, false) == on) { return; }
        prefs.edit().putBoolean(KEY_LISTENING, on).apply();
        try {
            TileService.requestListeningState(app,
                new ComponentName(app, JawnListenTileService.class));
        } catch (Throwable ignored) {
            // no Quick Settings panel on this device: the pref still stands
        }
    }

    /** Ask both widgets to redraw from the stored state. */
    static void refresh(Context context) {
        if (context == null) { return; }
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            if (manager == null) { return; }
            Class<?>[] providers = { JawnDashboardWidget.class, JawnQuickWidget.class };
            for (Class<?> provider : providers) {
                ComponentName component = new ComponentName(context, provider);
                int[] ids = manager.getAppWidgetIds(component);
                if (ids == null || ids.length == 0) { continue; }
                Intent update = new Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE);
                update.setComponent(component);
                update.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids);
                context.sendBroadcast(update);
            }
        } catch (Throwable t) {
            JawnLog.append("widgets: refresh failed: " + t);
        }
    }

    // ---- the doors -------------------------------------------------------

    /** The assistant's no-display entry point: overlay conversation, no WebUI. */
    static Intent assistantIntent(Context context) {
        Intent intent = new Intent(context, JawnAssistantActivity.class);
        intent.setAction(Intent.ACTION_ASSIST);
        return intent;
    }

    /** The one-shot circle-to-look surface over whatever app is underneath. */
    static Intent circleIntent(Context context) {
        return new Intent(context, JawnCircleActivity.class);
    }

    /**
     * The JawnOS app. An empty name is the ordinary view; a name opens that
     * app's own window ({@link JawnAppActivity#EXTRA_APP}).
     */
    static Intent appIntent(Context context, String app) {
        Intent intent = new Intent(context, JawnAppActivity.class);
        if (app != null && !app.isEmpty()) {
            intent.putExtra(JawnAppActivity.EXTRA_APP, app);
        }
        return intent;
    }

    /** The house's dialer (JawnDialerActivity answers ACTION_DIAL). */
    static Intent dialIntent() {
        return new Intent(Intent.ACTION_DIAL, Uri.parse("tel:"));
    }

    /**
     * An activity PendingIntent with the flags a home-screen surface needs:
     * it launches into its own task, and the creator's (our) identity is what
     * opens even a non-exported activity.
     */
    static PendingIntent activity(Context context, int requestCode, Intent intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static SharedPreferences prefs(Context context) {
        if (context == null) { return null; }
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            JawnLog.append("widgets: preferences unavailable: " + t);
            return null;
        }
    }
}
