package com.jawnos.app;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.jawnos.shared.jawnos.JawnConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * The saved places, as a <b>wake hint only</b>.
 *
 * The Perl tree writes {@code ~/.president/gps_geofences} with the circles it
 * cares about ({@code {"at":<ms>,"circles":[{"key","lat","lon","radius_m"}]}}).
 * Registering them with the platform lets the phone notice that it arrived
 * somewhere or left, and wake {@link JawnLocationService} for one real GPS fix
 * rather than waiting for the next scheduled beat. The hint never decides the
 * place: the server still requires {@code provider == "gps"} before it records
 * anything, and the receiver never writes {@code location.json}.
 *
 * The public Android SDK has no {@code android.app.Geofence}/{@code
 * GeofencingRequest} (those are Play services classes), so this uses the
 * platform's own geofencing entry point, {@link LocationManager#addProximityAlert}.
 * The framework implements it on the same geofence engine and reports both
 * transitions through {@link LocationManager#KEY_PROXIMITY_ENTERING}; there is
 * no request id, so each circle's {@code key} rides in the PendingIntent extra
 * and the index is the request code.
 *
 * Skipped entirely below API 29 (background geofencing semantics are the ones
 * this relies on), without {@code ACCESS_FINE_LOCATION}, or without
 * {@code ACCESS_BACKGROUND_LOCATION}. The file's modification time and a cheap
 * content hash gate the re-registration, and a call at most once a minute keeps
 * the check cheap.
 */
public final class JawnGeofenceManager {
    public static final String ACTION_GEOFENCE = "com.jawnos.app.GEOFENCE";
    public static final String EXTRA_KEY = "geofence_key";

    private static final String TAG = "JawnGeofence";
    private static final String KEY_FINGERPRINT = "geofence_fingerprint";
    private static final String KEY_FENCE_COUNT = "geofence_count";
    private static final int MAX_GEOFENCES = 100;
    private static final long SYNC_INTERVAL_MS = 60_000L;
    /** Negative expiration means the alert never expires on its own. */
    private static final long NEVER_EXPIRE_MS = -1L;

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
        LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        if (!hasFine(app)) {
            Log.w(TAG, "geofences skipped: ACCESS_FINE_LOCATION not granted");
            return;
        }
        if (!hasBackground(app)) {
            Log.w(TAG, "geofences skipped: ACCESS_BACKGROUND_LOCATION not granted");
            return;
        }

        File file = fenceFile();
        if (file == null || !file.exists()) {
            clearRegistered(app, lm);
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

            int previous = prefs.getInt(KEY_FENCE_COUNT, 0);
            JSONArray circles = new JSONObject(new String(bytes, StandardCharsets.UTF_8))
                    .optJSONArray("circles");
            // Drop the fences from the previous file before installing this one:
            // a removed place must stop waking the phone.
            for (int i = 0; i < previous; i++) {
                try {
                    lm.removeProximityAlert(fenceIntent(app, i, null));
                } catch (Exception ignored) {
                }
            }

            int installed = 0;
            if (circles != null) {
                for (int i = 0; i < circles.length() && installed < MAX_GEOFENCES; i++) {
                    JSONObject circle = circles.optJSONObject(i);
                    if (circle == null) continue;
                    String key = circle.optString("key", "");
                    double lat = circle.optDouble("lat", Double.NaN);
                    double lon = circle.optDouble("lon", Double.NaN);
                    double radius = circle.optDouble("radius_m", Double.NaN);
                    if (key.isEmpty() || Double.isNaN(lat) || Double.isInfinite(lat)
                            || Double.isNaN(lon) || Double.isInfinite(lon)
                            || lat < -90 || lat > 90 || lon < -180 || lon > 180
                            || Double.isNaN(radius) || Double.isInfinite(radius) || radius <= 0) {
                        continue;
                    }
                    try {
                        lm.addProximityAlert(lat, lon, (float) radius, NEVER_EXPIRE_MS,
                                fenceIntent(app, installed, key));
                        installed++;
                    } catch (SecurityException e) {
                        Log.w(TAG, "geofence not registered: permission denied", e);
                        break;
                    } catch (Exception e) {
                        Log.w(TAG, "geofence not registered for " + key, e);
                    }
                }
            }
            prefs.edit()
                    .putLong(KEY_FINGERPRINT, fingerprint)
                    .putInt(KEY_FENCE_COUNT, installed)
                    .apply();
            Log.i(TAG, "geofences synced: " + installed);
        } catch (Exception e) {
            Log.w(TAG, "geofences not synced", e);
        }
    }

    /** Remove every fence this manager registered (the service was stopped). */
    public static void clear(Context context) {
        if (Build.VERSION.SDK_INT < 29) return;
        Context app = context.getApplicationContext();
        LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        clearRegistered(app, lm);
    }

    private static void clearRegistered(Context app, LocationManager lm) {
        SharedPreferences prefs = JawnLocationService.prefs(app);
        int previous = prefs.getInt(KEY_FENCE_COUNT, 0);
        if (previous == 0 && !prefs.contains(KEY_FINGERPRINT)) return;
        for (int i = 0; i < previous; i++) {
            try {
                lm.removeProximityAlert(fenceIntent(app, i, null));
            } catch (Exception ignored) {
            }
        }
        prefs.edit()
                .putInt(KEY_FENCE_COUNT, 0)
                .remove(KEY_FINGERPRINT)
                .apply();
    }

    private static PendingIntent fenceIntent(Context context, int index, String key) {
        Intent intent = new Intent(context, JawnGeofenceReceiver.class)
                .setAction(ACTION_GEOFENCE);
        if (key != null) intent.putExtra(EXTRA_KEY, key);
        return PendingIntent.getBroadcast(context, index, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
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
