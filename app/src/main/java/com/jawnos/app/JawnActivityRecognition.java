package com.jawnos.app;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import com.google.android.gms.location.ActivityRecognition;
import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionRequest;
import com.google.android.gms.location.DetectedActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Low-power walk / cycle / still / vehicle transitions from Play Services.
 *
 * The location service infers motion from raw sensors (and must, when Play
 * services is absent). Activity Recognition is the platform's cheaper answer:
 * it delivers ENTER/EXIT transitions through a PendingIntent instead of
 * holding an accelerometer listener open. Registration is asynchronous; this
 * class records the outcome in SharedPreferences so {@link #status} can answer
 * without a Task.
 */
public final class JawnActivityRecognition {

    public static final String ACTION = "com.jawnos.app.ACTIVITY_TRANSITION";
    public static final String PREFS = "jawn_activity";
    public static final String KEY_REGISTERED = "activity_registered";
    public static final String KEY_LAST = "activity_last";
    public static final String KEY_BURST = "activity_burst";
    public static final String KEY_BURST_ID = "activity_burst_id";
    public static final String KEY_ERROR = "activity_error";

    private static final int REQUEST_CODE = 46100;

    private JawnActivityRecognition() {}

    /** Ask for the five transitions; the callback records whether it took. */
    public static JSONObject start(Context context) {
        JSONObject out = new JSONObject();
        try {
            Context app = context.getApplicationContext();
            if (Build.VERSION.SDK_INT >= 29
                    && context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                        != PackageManager.PERMISSION_GRANTED) {
                out.put("requested", false);
                out.put("registered", false);
                out.put("error", "permission_denied");
                out.put("permission", Manifest.permission.ACTIVITY_RECOGNITION);
                return out;
            }
            final SharedPreferences prefs = prefs(app);
            ActivityTransitionRequest request = new ActivityTransitionRequest(transitions());
            ActivityRecognition.getClient(app)
                .requestActivityTransitionUpdates(request, pendingIntent(app))
                .addOnSuccessListener(ignored -> prefs.edit()
                    .putBoolean(KEY_REGISTERED, true)
                    .remove(KEY_ERROR)
                    .apply())
                .addOnFailureListener(error -> prefs.edit()
                    .putBoolean(KEY_REGISTERED, false)
                    .putString(KEY_ERROR, String.valueOf(error == null ? "unknown" : error.getMessage()))
                    .apply());
            out.put("requested", true);
            out.put("registered", prefs.getBoolean(KEY_REGISTERED, false));
        } catch (Throwable t) {
            try {
                out.put("requested", false);
                out.put("registered", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Remove the transitions; the callback clears the recorded state. */
    public static JSONObject stop(Context context) {
        JSONObject out = new JSONObject();
        try {
            Context app = context.getApplicationContext();
            final SharedPreferences prefs = prefs(app);
            ActivityRecognition.getClient(app)
                .removeActivityTransitionUpdates(pendingIntent(app))
                .addOnSuccessListener(ignored -> prefs.edit()
                    .putBoolean(KEY_REGISTERED, false)
                    .remove(KEY_ERROR)
                    .apply())
                .addOnFailureListener(error -> prefs.edit()
                    .putString(KEY_ERROR, String.valueOf(error == null ? "unknown" : error.getMessage()))
                    .apply());
            out.put("requested", true);
            out.put("registered", prefs.getBoolean(KEY_REGISTERED, false));
        } catch (Throwable t) {
            try {
                out.put("requested", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Whether a registration took, plus the last transition and the whole burst. */
    public static JSONObject status(Context context) {
        JSONObject out = new JSONObject();
        try {
            SharedPreferences prefs = prefs(context.getApplicationContext());
            out.put("registered", prefs.getBoolean(KEY_REGISTERED, false));
            String last = prefs.getString(KEY_LAST, null);
            if (last != null && !last.isEmpty()) {
                try { out.put("last", new JSONObject(last)); } catch (Throwable ignored) {}
            }
            String burst = prefs.getString(KEY_BURST, null);
            if (burst != null && !burst.isEmpty()) {
                try { out.put("burst", new JSONArray(burst)); } catch (Throwable ignored) {}
            }
            String burstId = prefs.getString(KEY_BURST_ID, null);
            if (burstId != null && !burstId.isEmpty()) out.put("burst_id", burstId);
            String error = prefs.getString(KEY_ERROR, null);
            if (error != null && !error.isEmpty()) out.put("error", error);
        } catch (Throwable ignored) {}
        return out;
    }

    /** A stable name for a DetectedActivity type, shared with the receiver. */
    public static String typeName(int type) {
        switch (type) {
            case DetectedActivity.IN_VEHICLE: return "in_vehicle";
            case DetectedActivity.ON_BICYCLE: return "on_bicycle";
            case DetectedActivity.ON_FOOT: return "on_foot";
            case DetectedActivity.RUNNING: return "running";
            case DetectedActivity.STILL: return "still";
            case DetectedActivity.TILTING: return "tilting";
            case DetectedActivity.WALKING: return "walking";
            default: return "unknown";
        }
    }

    private static List<ActivityTransition> transitions() {
        int[] types = new int[] {
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.STILL
        };
        List<ActivityTransition> out = new ArrayList<>();
        for (int type : types) {
            out.add(new ActivityTransition.Builder()
                .setActivityType(type)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                .build());
            out.add(new ActivityTransition.Builder()
                .setActivityType(type)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                .build());
        }
        return out;
    }

    /**
     * Play Services fills the transition extras into this intent, so it stays
     * mutable on Android 12+; an immutable PendingIntent would drop them.
     */
    private static PendingIntent pendingIntent(Context context) {
        Intent intent = new Intent(context, JawnActivityReceiver.class).setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
