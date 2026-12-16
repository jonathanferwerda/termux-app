package com.jawnos.app;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.tasks.OnCompleteListener;
import com.google.android.gms.tasks.OnFailureListener;
import com.google.android.gms.tasks.OnSuccessListener;
import com.google.android.gms.tasks.Task;
import com.jawnos.shared.jawnos.JawnConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The saved places, as a <b>wake hint only</b>.
 *
 * The Perl tree writes {@code ~/.president/gps_geofences} with the circles it
 * cares about ({@code {"at":<ms>,"circles":[{"key","lat","lon","radius_m"}]}}).
 * Registering them with Play Services lets the phone notice that it arrived
 * somewhere or left, and wake {@link JawnLocationService} for one real GPS fix
 * rather than waiting for the next scheduled beat. The hint never decides the
 * place: the server still requires {@code provider == "gps"} before it records
 * anything, and the receiver never writes {@code location.json}.
 *
 * This uses the official {@link GeofencingClient} (ENTER/EXIT, two-minute
 * notification responsiveness, one hundred fences). The platform SDK has no
 * public geofencing API of its own, so a device without Google Play services
 * simply skips the hint; the server's {@code gps_hold} still covers the resting
 * beat, so the loss is an early wake, not the place or the battery saving.
 *
 * Skipped entirely below API 29, without {@code ACCESS_FINE_LOCATION}, without
 * {@code ACCESS_BACKGROUND_LOCATION}, or when Play services is unavailable.
 * The file's modification time and a cheap content hash gate re-registration,
 * and a call at most once a minute keeps the check cheap.
 */
public final class JawnGeofenceManager {
    public static final String ACTION_GEOFENCE = "com.jawnos.app.GEOFENCE";

    private static final String TAG = "JawnGeofence";
    private static final String KEY_FINGERPRINT = "geofence_fingerprint";
    private static final String KEY_FENCE_COUNT = "geofence_count";
    private static final int MAX_GEOFENCES = 100;
    private static final long SYNC_INTERVAL_MS = 60_000L;
    /** A hint need not be instant: two minutes keeps wakeups sparse. */
    private static final int NOTIFICATION_RESPONSIVENESS_MS = 120_000;

    private static final Object LOCK = new Object();
    private static long lastSyncAttempt = 0L;

    private JawnGeofenceManager() {
    }

    /** Register the circles in {@code gps_geofences}, at most once a minute. */
    public static void sync(Context context) {
        if (Build.VERSION.SDK_INT < 29) return;
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (lastSyncAttempt != 0L && now - lastSyncAttempt < SYNC_INTERVAL_MS) return;
            lastSyncAttempt = now;
        }

        Context app = context.getApplicationContext();
        if (!hasFine(app)) {
            Log.w(TAG, "geofences skipped: ACCESS_FINE_LOCATION not granted");
            return;
        }
        if (!hasBackground(app)) {
            Log.w(TAG, "geofences skipped: ACCESS_BACKGROUND_LOCATION not granted");
            return;
        }
        if (!playServicesAvailable(app)) {
            Log.i(TAG, "geofences skipped: Google Play services unavailable");
            return;
        }

        File file = fenceFile();
        if (file == null || !file.exists()) {
            clearRegistered(app);
            return;
        }
        try {
            byte[] bytes = readAll(file);
            if (bytes.length == 0) return;
            long fingerprint = fingerprint(file, bytes);
            SharedPreferences prefs = JawnLocationService.prefs(app);
            if (prefs.contains(KEY_FINGERPRINT)
                    && prefs.getLong(KEY_FINGERPRINT, 0L) == fingerprint) {
                return;
            }

            JSONArray circles = new JSONObject(new String(bytes, StandardCharsets.UTF_8))
                    .optJSONArray("circles");
            List<Geofence> fences = new ArrayList<Geofence>();
            if (circles != null) {
                for (int i = 0; i < circles.length() && fences.size() < MAX_GEOFENCES; i++) {
                    JSONObject circle = circles.optJSONObject(i);
                    if (circle == null) continue;
                    String key = circle.optString("key", "");
                    double lat = circle.optDouble("lat", Double.NaN);
                    double lon = circle.optDouble("lon", Double.NaN);
                    double radius = circle.optDouble("radius_m", Double.NaN);
                    if (key.isEmpty() || key.length() > 100
                            || Double.isNaN(lat) || Double.isInfinite(lat)
                            || Double.isNaN(lon) || Double.isInfinite(lon)
                            || lat < -90 || lat > 90 || lon < -180 || lon > 180
                            || Double.isNaN(radius) || Double.isInfinite(radius) || radius <= 0) {
                        continue;
                    }
                    try {
                        fences.add(new Geofence.Builder()
                                .setRequestId(key)
                                .setCircularRegion(lat, lon, (float) radius)
                                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                                .setNotificationResponsiveness(NOTIFICATION_RESPONSIVENESS_MS)
                                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER
                                        | Geofence.GEOFENCE_TRANSITION_EXIT)
                                .build());
                    } catch (IllegalArgumentException e) {
                        Log.w(TAG, "geofence not built for " + key, e);
                    }
                }
            }

            if (fences.isEmpty()) {
                clearRegistered(app);
                return;
            }

            GeofencingRequest request = new GeofencingRequest.Builder()
                    .setInitialTrigger(0)
                    .addGeofences(fences)
                    .build();
            final PendingIntent pending = fenceIntent(app);
            final int installed = fences.size();
            GeofencingClient client = LocationServices.getGeofencingClient(app);
            // Replace, rather than accumulate: a removed place must stop waking
            // the phone. Removal completes before the new set is added.
            client.removeGeofences(pending).addOnCompleteListener(
                    new OnCompleteListener<Void>() {
                        @Override
                        public void onComplete(Task<Void> task) {
                            add(app, client, request, pending, fingerprint, installed);
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "geofences not synced", e);
        }
    }

    private static void add(final Context app, GeofencingClient client, GeofencingRequest request,
                            PendingIntent pending, final long fingerprint, final int installed) {
        try {
            client.addGeofences(request, pending)
                    .addOnSuccessListener(new OnSuccessListener<Void>() {
                        @Override
                        public void onSuccess(Void unused) {
                            JawnLocationService.prefs(app).edit()
                                    .putLong(KEY_FINGERPRINT, fingerprint)
                                    .putInt(KEY_FENCE_COUNT, installed)
                                    .apply();
                            Log.i(TAG, "geofences synced: " + installed);
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override
                        public void onFailure(Exception e) {
                            Log.w(TAG, "geofences not added", e);
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "geofences not added", e);
        }
    }

    /** Remove every fence this manager registered (the service was stopped). */
    public static void clear(Context context) {
        if (Build.VERSION.SDK_INT < 29) return;
        Context app = context.getApplicationContext();
        if (!playServicesAvailable(app)) {
            clearPrefs(app);
            return;
        }
        clearRegistered(app);
    }

    private static void clearRegistered(final Context app) {
        SharedPreferences prefs = JawnLocationService.prefs(app);
        if (!prefs.contains(KEY_FINGERPRINT) && prefs.getInt(KEY_FENCE_COUNT, 0) == 0) return;
        try {
            LocationServices.getGeofencingClient(app).removeGeofences(fenceIntent(app))
                    .addOnCompleteListener(new OnCompleteListener<Void>() {
                        @Override
                        public void onComplete(Task<Void> task) {
                            clearPrefs(app);
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "geofences not removed", e);
        }
    }

    private static void clearPrefs(Context app) {
        JawnLocationService.prefs(app).edit()
                .putInt(KEY_FENCE_COUNT, 0)
                .remove(KEY_FINGERPRINT)
                .apply();
    }

    private static PendingIntent fenceIntent(Context context) {
        Intent intent = new Intent(context, JawnGeofenceReceiver.class)
                .setAction(ACTION_GEOFENCE);
        return PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static boolean playServicesAvailable(Context context) {
        try {
            return GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
                    == ConnectionResult.SUCCESS;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasFine(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean hasBackground(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static File fenceFile() {
        return new File(new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president"), "gps_geofences");
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) Math.min(file.length(), 64 * 1024)];
            int read = in.read(buffer);
            if (read <= 0) return new byte[0];
            byte[] out = new byte[read];
            System.arraycopy(buffer, 0, out, 0, read);
            return out;
        }
    }

    /** mtime plus FNV-1a over the bytes: a rewrite with the same mtime still counts. */
    private static long fingerprint(File file, byte[] bytes) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            hash ^= (b & 0xff);
            hash *= 0x100000001b3L;
        }
        return hash ^ (file.lastModified() * 0x9E3779B97F4A7C15L) ^ bytes.length;
    }
}
