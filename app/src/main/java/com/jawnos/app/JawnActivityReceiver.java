package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionEvent;
import com.google.android.gms.location.ActivityTransitionResult;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Walk / cycle / still / vehicle transitions arrived.
 *
 * A broadcast can carry more than one transition - a walk ending and still
 * beginning, for example, arrive together. The whole burst is kept in order,
 * with a stable id, so the house can apply every transition once instead of
 * losing all but the last. The newest event is still kept by itself for the
 * current-motion answer. The house is poked through the same bridge the message
 * checks use.
 */
public class JawnActivityReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!ActivityTransitionResult.hasResult(intent)) return;
        ActivityTransitionResult result = ActivityTransitionResult.extractResult(intent);
        if (result == null) return;
        List<ActivityTransitionEvent> events = result.getTransitionEvents();
        if (events == null || events.isEmpty()) return;

        long now = System.currentTimeMillis();
        List<JawnActivityBurst.Event> burst = new ArrayList<>(events.size());
        for (ActivityTransitionEvent event : events) {
            if (event == null) continue;
            burst.add(new JawnActivityBurst.Event(
                JawnActivityRecognition.typeName(event.getActivityType()),
                event.getTransitionType() == ActivityTransition.ACTIVITY_TRANSITION_ENTER ? "enter" : "exit",
                now,
                event.getElapsedRealTimeNanos()));
        }
        if (burst.isEmpty()) return;

        JawnActivityBurst.Event newest = burst.get(burst.size() - 1);
        JSONObject record = new JSONObject();
        try {
            record.put("type", newest.type);
            record.put("transition", newest.transition);
            record.put("at", newest.at);
            record.put("elapsed_ns", newest.elapsedNs);
        } catch (Throwable ignored) {}

        SharedPreferences prefs = context.getSharedPreferences(
            JawnActivityRecognition.PREFS, Context.MODE_PRIVATE);
        String burstId = JawnActivityBurst.id(burst);
        prefs.edit()
            .putString(JawnActivityRecognition.KEY_LAST, record.toString())
            .putString(JawnActivityRecognition.KEY_BURST, JawnActivityBurst.encode(burst))
            .putString(JawnActivityRecognition.KEY_BURST_ID, burstId)
            .putBoolean(JawnActivityRecognition.KEY_REGISTERED, true)
            .putInt(JawnActivityRecognition.KEY_RECEIVED,
                prefs.getInt(JawnActivityRecognition.KEY_RECEIVED, 0) + 1)
            .putLong(JawnActivityRecognition.KEY_RECEIVED_AT, now)
            .remove(JawnActivityRecognition.KEY_ERROR)
            .apply();

        // A drive is easy to miss when the only witness is a quiet broadcast;
        // this line is what makes the probe (and a `tail` of the phone log)
        // show that Play Services delivered it.
        JawnLog.append("activity: " + burst.size() + " event(s) " + newest.type
            + " " + newest.transition + " burst=" + burstId + " at=" + now);

        JawnPhoneBridge.notifyHouse(context, "activity");
    }
}
