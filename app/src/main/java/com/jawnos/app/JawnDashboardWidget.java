package com.jawnos.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import com.jawnos.R;

/**
 * The home-screen dashboard: a JawnOS header, the house's short status line
 * and three one-tap doors - Ask, Circle, Open - so the surfaces that matter
 * are reachable from the home screen without the WebUI or the overlay being
 * up first.
 *
 * Nothing here reads a field or touches the network: the status is a pref
 * ({@link JawnWidgets}), the buttons are PendingIntents, so a card drawn by a
 * cold process is the same card a warm one draws. The host redraws every 30
 * minutes ({@code updatePeriodMillis}); {@link #ACTION_REFRESH} redraws the
 * placed cards at once from the stored state. The receiver is exported (the
 * host's widget broadcasts require it) and therefore takes no payload: a
 * redraw reads the pref, so no other app can put words on the card. The
 * status is only ever written in-process, by {@link JawnWidgets#setStatus}.
 */
public class JawnDashboardWidget extends AppWidgetProvider {

    /** Redraw now, from the stored state. Carries no data. */
    public static final String ACTION_REFRESH = "com.jawnos.app.JAWN_WIDGET_REFRESH";

    // Distinct per door, so the three PendingIntents never alias each other.
    private static final int REQ_ASK = 0x4A50;
    private static final int REQ_CIRCLE = 0x4A51;
    private static final int REQ_OPEN = 0x4A52;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        if (manager == null || appWidgetIds == null) { return; }
        RemoteViews views = views(context);
        for (int id : appWidgetIds) {
            try {
                manager.updateAppWidget(id, views);
            } catch (Throwable t) {
                JawnLog.append("dashboard widget: update failed: " + t);
            }
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_REFRESH.equals(action)) {
            updateAll(context);
            return;
        }
        super.onReceive(context, intent);
    }

    /** Redraw every placed card (a refresh or a status write lands here). */
    static void updateAll(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            if (manager == null) { return; }
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, JawnDashboardWidget.class));
            if (ids == null || ids.length == 0) { return; }
            RemoteViews views = views(context);
            for (int id : ids) {
                manager.updateAppWidget(id, views);
            }
        } catch (Throwable t) {
            JawnLog.append("dashboard widget: redraw failed: " + t);
        }
    }

    /** The card. Every door is an activity PendingIntent (creator identity). */
    static RemoteViews views(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.jawn_dashboard_widget);
        views.setTextViewText(R.id.jawn_dashboard_status, JawnWidgets.status(context));

        PendingIntent ask = JawnWidgets.activity(context, REQ_ASK,
            JawnWidgets.assistantIntent(context));
        PendingIntent circle = JawnWidgets.activity(context, REQ_CIRCLE,
            JawnWidgets.circleIntent(context));
        PendingIntent open = JawnWidgets.activity(context, REQ_OPEN,
            JawnWidgets.appIntent(context, ""));

        views.setOnClickPendingIntent(R.id.jawn_dashboard_ask, ask);
        views.setOnClickPendingIntent(R.id.jawn_dashboard_circle, circle);
        views.setOnClickPendingIntent(R.id.jawn_dashboard_open, open);
        return views;
    }
}
