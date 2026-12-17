package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionEvent;
import com.google.android.gms.location.ActivityTransitionResult;

import org.json.JSONObject;

import java.util.List;

/**
 * A walk / cycle / still / vehicle transition arrived.
 *
 * The event is kept as the latest one only (the house reads a current motion
 * state, not a step history); a person crossing between two activities can
 * deliver a short burst, so the last event in the result wins. The house is
 * poked through the same bridge the message checks use.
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
        ActivityTransitionEvent last = events.get(events.size() - 1);
        if (last == null) return;

        JSONObject record = new JSONObject();
        try {
            record.put("type", JawnActivityRecognition.typeName(last.getActivityType()));
            record.put("transition",
                last.getTransitionType() == ActivityTransition.ACTIVITY_TRANSITION_ENTER ? "enter" : "exit");
            record.put("at", System.currentTimeMillis());
            record.put("elapsed_ns", last.getElapsedRealTimeNanos());
        } catch (Throwable ignored) {}

        SharedPreferences prefs = context.getSharedPreferences(
            JawnActivityRecognition.PREFS, Context.MODE_PRIVATE);
        prefs.edit()
            .putString(JawnActivityRecognition.KEY_LAST, record.toString())
            .putBoolean(JawnActivityRecognition.KEY_REGISTERED, true)
            .remove(JawnActivityRecognition.KEY_ERROR)
            .apply();

        JawnPhoneBridge.notifyHouse(context, "activity");
    }
}
