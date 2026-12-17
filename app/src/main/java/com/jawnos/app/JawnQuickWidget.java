package com.jawnos.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.widget.RemoteViews;

import com.jawnos.R;

/**
 * The compact home-screen strip: four one-tap doors - Listen, Circle, Budget,
 * Phone - with no status and no periodic redraw, so it costs nothing between
 * taps.
 *
 * Every door is an activity PendingIntent built here from a cold process:
 * Listen raises the assistant's conversation (the overlay, not the WebUI),
 * Circle takes a shape over whatever is on screen, Budget opens that app's own
 * window, and Phone opens the house dialer.
 */
public class JawnQuickWidget extends AppWidgetProvider {

    // Distinct per door, so the four PendingIntents never alias each other.
    private static final int REQ_LISTEN = 0x4A60;
    private static final int REQ_CIRCLE = 0x4A61;
    private static final int REQ_BUDGET = 0x4A62;
    private static final int REQ_PHONE = 0x4A63;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        if (manager == null || appWidgetIds == null) { return; }
        RemoteViews views = views(context);
        for (int id : appWidgetIds) {
            try {
                manager.updateAppWidget(id, views);
            } catch (Throwable t) {
                JawnLog.append("quick widget: update failed: " + t);
            }
        }
    }

    /** The strip. Listen is the assistant door, as the QS tile's is. */
    static RemoteViews views(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.jawn_quick_widget);

        PendingIntent listen = JawnWidgets.activity(context, REQ_LISTEN,
            JawnWidgets.assistantIntent(context));
        PendingIntent circle = JawnWidgets.activity(context, REQ_CIRCLE,
            JawnWidgets.circleIntent(context));
        PendingIntent budget = JawnWidgets.activity(context, REQ_BUDGET,
            JawnWidgets.appIntent(context, "budget"));
        PendingIntent phone = JawnWidgets.activity(context, REQ_PHONE,
            JawnWidgets.dialIntent());

        views.setOnClickPendingIntent(R.id.jawn_quick_listen, listen);
        views.setOnClickPendingIntent(R.id.jawn_quick_circle, circle);
        views.setOnClickPendingIntent(R.id.jawn_quick_budget, budget);
        views.setOnClickPendingIntent(R.id.jawn_quick_phone, phone);
        return views;
    }
}
