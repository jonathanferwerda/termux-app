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
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Low-power walk / cycle / still / vehicle transitions from Play Services.
 *
 * The location service infers motion from raw sensors (and must, when Play
 * services is absent). Activity Recognition is the platform's cheaper answer:
 * it delivers ENTER/EXIT transitions through a PendingIntent instead of
 * holding an accelerometer listener open. Registration is asynchronous; this
 * class records the outcome in SharedPreferences so {@link #status} can answer
 * without a Task.
 *
 * A registration is not part of the app process. An APK update, a force-stop
 * or a battery sweep can drop it while the pref still says registered, and
 * nothing would arrive again until somebody saved the rules. {@link #ensure}
 * asks again on every process start when the person has ever wanted activity,
 * and {@link #probe} reports the real Task result for the Configure card.
 */
public final class JawnActivityRecognition {

    public static final String ACTION = "com.jawnos.app.ACTIVITY_TRANSITION";
    public static final String PREFS = "jawn_activity";
    public static final String KEY_WANTED = "activity_wanted";
    public static final String KEY_REGISTERED = "activity_registered";
    public static final String KEY_REGISTERED_AT = "activity_registered_at";
    public static final String KEY_LAST = "activity_last";
    public static final String KEY_BURST = "activity_burst";
    public static final String KEY_BURST_ID = "activity_burst_id";
    public static final String KEY_RECEIVED = "activity_received";
    public static final String KEY_RECEIVED_AT = "activity_received_at";
    public static final String KEY_ERROR = "activity_error";

    private static final int REQUEST_CODE = 46100;
    private static final long START_WAIT_MS = 3000;
    private static final long PROBE_WAIT_MS = 5000;

    private JawnActivityRecognition() {}

    /** Ask without waiting; the listeners keep the saved state truthful. */
    public static JSONObject start(Context context) {
        return request(context, false, 0);
    }

    /** Ask and wait for the Play Services Task, for the bridge and the probe. */
    public static JSONObject startNow(Context context) {
        return request(context, true, START_WAIT_MS);
    }

    /**
     * Re-ask on a process start when the person has ever asked for activity.
     * Called from the DeviceService start, so an update or a reboot repairs the
     * registration without a person opening Configure.
     */
    public static void ensure(Context context) {
        try {
            if (wanted(context)) request(context, false, 0);
        }
        catch (Throwable ignored) {}
    }

    /** The waiting form of {@link #ensure}, for a broadcast's background thread. */
    public static JSONObject ensureNow(Context context) {
        if (!wanted(context)) return new JSONObject();
        return request(context, true, START_WAIT_MS);
    }

    /**
     * Re-ask, wait for the answer, and return the saved state. A probe is the
     * one call that both repairs a missing registration and reports whether the
     * platform accepted it, so the Configure card can say more than "saved".
     */
    public static JSONObject probe(Context context) {
        JSONObject registration = request(context, true, PROBE_WAIT_MS);
        JSONObject out = status(context);
        try { out.put("registration", registration); } catch (Throwable ignored) {}
        return out;
    }

    /** Remove the transitions; the callback clears the recorded state. */
    public static JSONObject stop(Context context) {
        JSONObject out = new JSONObject();
        try {
            Context app = context.getApplicationContext();
            final SharedPreferences prefs = prefs(app);
            prefs.edit().putBoolean(KEY_WANTED, false).apply();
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
            boolean registered = prefs.getBoolean(KEY_REGISTERED, false);
            out.put("registered", registered);
            out.put("wanted", prefs.getBoolean(KEY_WANTED, registered));
            long registeredAt = prefs.getLong(KEY_REGISTERED_AT, 0);
            if (registeredAt > 0) out.put("registered_at", registeredAt);
            int received = prefs.getInt(KEY_RECEIVED, 0);
            if (received > 0) out.put("received", received);
            long receivedAt = prefs.getLong(KEY_RECEIVED_AT, 0);
            if (receivedAt > 0) out.put("received_at", receivedAt);
            out.put("app_version", com.jawnos.BuildConfig.VERSION_NAME);
            out.put("version_code", com.jawnos.BuildConfig.VERSION_CODE);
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

    private static boolean wanted(Context context) {
        SharedPreferences p = prefs(context.getApplicationContext());
        // The older app only saved "registered"; treat that as a wish so an
        // install that predates the wanted key is repaired too.
        return p.getBoolean(KEY_WANTED, p.getBoolean(KEY_REGISTERED, false));
    }

    private static JSONObject request(Context context, boolean wait, long timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            Context app = context.getApplicationContext();
            final SharedPreferences prefs = prefs(app);
            // Asking is the person's choice even before the permission lands:
            // the next service start retries instead of forgetting the rule.
            prefs.edit().putBoolean(KEY_WANTED, true).apply();
            if (Build.VERSION.SDK_INT >= 29
                    && app.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                        != PackageManager.PERMISSION_GRANTED) {
                prefs.edit()
                    .putBoolean(KEY_REGISTERED, false)
                    .putString(KEY_ERROR, "permission_denied")
                    .apply();
                out.put("requested", false);
                out.put("registered", false);
                out.put("ok", false);
                out.put("error", "permission_denied");
                out.put("permission", Manifest.permission.ACTIVITY_RECOGNITION);
                return out;
            }
            Task<Void> task = ActivityRecognition.getClient(app)
                .requestActivityTransitionUpdates(new ActivityTransitionRequest(transitions()), pendingIntent(app));
            // The listeners keep the saved state truthful even when this call
            // does not wait, or when the Task outlives it.
            task.addOnSuccessListener(ignored -> prefs.edit()
                    .putBoolean(KEY_REGISTERED, true)
                    .putLong(KEY_REGISTERED_AT, System.currentTimeMillis())
                    .remove(KEY_ERROR)
                    .apply())
                .addOnFailureListener(error -> prefs.edit()
                    .putBoolean(KEY_REGISTERED, false)
                    .putString(KEY_ERROR, String.valueOf(error == null ? "unknown" : error.getMessage()))
                    .apply());

            boolean completed = false;
            if (wait) {
                try {
                    Tasks.await(task, Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS);
                }
                catch (Throwable ignored) {}
                completed = task.isComplete();
            }

            if (completed && task.isSuccessful()) {
                long at = System.currentTimeMillis();
                prefs.edit()
                    .putBoolean(KEY_REGISTERED, true)
                    .putLong(KEY_REGISTERED_AT, at)
                    .remove(KEY_ERROR)
                    .apply();
                out.put("requested", true);
                out.put("registered", true);
                out.put("registered_at", at);
                out.put("ok", true);
            }
            else if (completed) {
                Exception failure = task.getException();
                String error = failure == null ? "registration_failed" : String.valueOf(failure.getMessage());
                prefs.edit()
                    .putBoolean(KEY_REGISTERED, false)
                    .putString(KEY_ERROR, error)
                    .apply();
                out.put("requested", true);
                out.put("registered", false);
                out.put("ok", false);
                out.put("error", error);
            }
            else {
                // The Task is still in flight; the listener will settle it.
                boolean registered = prefs.getBoolean(KEY_REGISTERED, false);
                out.put("requested", true);
                out.put("registered", registered);
                out.put("ok", registered);
                out.put("pending", true);
            }
        } catch (Throwable t) {
            try {
                out.put("requested", false);
                out.put("registered", false);
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static List<ActivityTransition> transitions() {
        int[] types = new int[] {
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.ON_FOOT,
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
