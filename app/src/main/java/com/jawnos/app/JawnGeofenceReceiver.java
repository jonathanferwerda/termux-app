package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingEvent;

/**
 * A saved place was entered or left. This is only a trigger: it asks
 * {@link JawnLocationService} for one real GPS fix, and the server still
 * requires {@code provider == "gps"} before it records a place or acts on it.
 *
 * Events are debounced by a static timestamp because crossing a small circle
 * can deliver enter/exit pairs, and the service already samples on a beat; one
 * extra GNSS power-up a minute is the most this hint may cost.
 */
public class JawnGeofenceReceiver extends BroadcastReceiver {
    private static final String TAG = "JawnGeofence";
    private static final long MIN_SAMPLE_INTERVAL_MS = 60_000L;

    private static long lastSampleAt = 0L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        GeofencingEvent event = GeofencingEvent.fromIntent(intent);
        if (event == null) return;
        if (event.hasError()) {
            Log.w(TAG, "geofence event error: " + event.getErrorCode());
            return;
        }
        int transition = event.getGeofenceTransition();
        if (transition != Geofence.GEOFENCE_TRANSITION_ENTER
                && transition != Geofence.GEOFENCE_TRANSITION_EXIT) {
            return;
        }
        if (!JawnLocationService.isEnabled(context)) {
            Log.i(TAG, "geofence event ignored: location is off");
            return;
        }

        boolean sample;
        synchronized (JawnGeofenceReceiver.class) {
            long now = SystemClock.elapsedRealtime();
            sample = lastSampleAt == 0L || now - lastSampleAt >= MIN_SAMPLE_INTERVAL_MS;
            if (sample) lastSampleAt = now;
        }
        if (!sample) return;

        Log.i(TAG, "geofence "
                + (transition == Geofence.GEOFENCE_TRANSITION_ENTER ? "enter" : "exit")
                + ": requesting one GPS fix");
        try {
            JawnLocationService.sample(context);
        } catch (Exception e) {
            Log.w(TAG, "could not ask for a geofence fix", e);
        }
    }
}
