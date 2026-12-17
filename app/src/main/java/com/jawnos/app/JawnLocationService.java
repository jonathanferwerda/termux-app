package com.jawnos.app;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.jawnos.R;
import com.jawnos.shared.jawnos.JawnConstants;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The house's only source of place: a foreground service that reads the
 * <b>GPS provider</b> and nothing else.
 *
 * The web view's geolocation (and termux-location's network provider) can answer
 * from Wi-Fi or a cell tower while still reporting a plausible accuracy, which
 * put the person in places they had never been. This service exists so the
 * manager can say "this machine's place is the GPS fix in this file" and mean
 * it: every record it writes names {@code provider: "gps"}.
 *
 * The latest fix is written to {@code ~/.president/location.json} for the Perl
 * tree to read without shelling out, and handed to the page through
 * {@link JawnLocationBridge} as {@code window.JawnLocation}.
 *
 * Battery: the service is a location foreground service, so Android keeps the
 * process and wakes it when a fix arrives. It holds no permanent wake lock: a
 * scheduled receiver ({@link JawnScheduledWakeReceiver}) takes a short CPU-only lock once
 * per navigation interval so the Perl tree can run its due utilities, then lets
 * the device sleep again. At the resting pace, GPS is motion-gated: low-power
 * wake-up trigger sensors (significant motion, tilt, pick-up) and an optional
 * step counter mark movement. When the beat arrives and no motion happened
 * since the last fresh GPS fix, the service publishes a {@code still:true}
 * heartbeat that reuses the last valid GPS fix instead of powering GNSS; a
 * fresh one-shot fix is requested on motion, after {@link #STILL_REFIX_MS}
 * without a new fix, or when there is no valid prior GPS fix (and always when
 * no motion sensor could be registered). A server hold in
 * {@code ~/.president/gps_hold} can absorb motion that the last fix already
 * accounts for, and {@link JawnGeofenceManager} registers the person's saved
 * places as a wake hint only. A standing listener is held only
 * while a running appointment asks for fixes faster than
 * {@link #FAST_PACE_MS}. Network/fused providers are never used.
 */
public class JawnLocationService extends Service {
    public static final String ACTION_START = "com.jawnos.app.LOCATION_START";
    public static final String ACTION_STOP = "com.jawnos.app.LOCATION_STOP";
    public static final String ACTION_SAMPLE = "com.jawnos.app.LOCATION_SAMPLE";
    public static final String EXTRA_MIN_TIME_MS = "min_time_ms";
    public static final String EXTRA_MIN_DISTANCE_M = "min_distance_m";

    public static final String PREFS = "jawnos";
    public static final String KEY_LOCATION_ON = "location_on";
    public static final String KEY_LOCATION_MIN_TIME = "location_min_time_ms";
    public static final String KEY_LOCATION_MIN_DISTANCE = "location_min_distance_m";
    public static final long DEFAULT_MIN_TIME_MS = 4 * 60 * 1000L;
    public static final float DEFAULT_MIN_DISTANCE_M = 0f;

    /** A pace this short means a running app wants fixes often (navigation at
     *  seconds, a travel route at a minute). A standing listener is worth its
     *  power then. At or above it the scheduled wake asks for one one-shot fix
     *  and the GNSS engine powers down in between, instead of staying in
     *  high-accuracy mode all day for a four-minute delivery. */
    private static final long FAST_PACE_MS = 2 * 60 * 1000L;

    /** A resting still heartbeat never hides an old fix forever: after this
     *  long, the next beat asks for a fresh GPS fix even without motion. */
    private static final long STILL_REFIX_MS = 6 * 60 * 60 * 1000L;
    /** A one-shot fresh fix that has not landed by then is no longer waited on. */
    private static final long FIX_TIMEOUT_MS = 25_000L;

    private static final String CHANNEL = "jawn_location";
    private static final int NOTIF_ID = 0x4A4C;

    /** The last JSON written, so the page and the file agree without a read. */
    private static volatile String latestJson = "";
    private static volatile boolean running = false;
    /** A one-shot fresh GPS fix is in flight (used by the wake receiver). */
    private static volatile boolean fixPending = false;
    /** Whether motion happened since the last fresh GPS fix. Starts true so a
     *  service start/restart always gets one fresh fix. */
    private volatile boolean movedSinceFix = true;

    private LocationManager locationManager;
    private boolean updatesOn = false;
    private int satellitesUsed = 0;
    private int satellitesInView = 0;
    private long currentMinTimeMs = -1;
    private static JawnLocationService instance;

    // Low-power motion watch (wake-up trigger sensors + optional step counter).
    private SensorManager sensorManager;
    private final List<Sensor> armedTriggers = new ArrayList<>();
    private final Map<Sensor, TriggerEventListener> triggerListeners = new HashMap<>();
    private SensorEventListener stepListener;
    private boolean stepRegistered = false;
    private boolean motionWatchStarted = false;
    /** True when at least one motion sensor is actually armed. If false, the
     *  resting wake falls back to requesting a fresh fix every beat. */
    private volatile boolean motionWatchActive = false;

    // One-shot fix completion watchdog.
    private Handler mainHandler;
    private final Runnable fixTimeout = new Runnable() {
        @Override
        public void run() {
            fixPending = false;
        }
    };

    // ---------------------------------------------------------------- public

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_LOCATION_ON, false);
    }

    /** The resting pace. The manager writes the navigation pool's seconds to
     *  {@code ~/.president/gps_pace}, so editing that pool in Configure -> Sys
     *  moves the phone's own sampling and wake interval too; the stored setting
     *  is the fallback and four minutes the last resort. */
    public static long restingPaceMs(Context context) {
        File file = new File(new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president"), "gps_pace");
        if (file.exists()) {
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] bytes = new byte[32];
                int read = in.read(bytes);
                if (read > 0) {
                    long seconds = Long.parseLong(new String(bytes, 0, read, StandardCharsets.UTF_8).trim());
                    if (seconds >= 60 && seconds <= 30 * 60) return seconds * 1000L;
                }
            } catch (Exception ignored) {
            }
        }
        return prefs(context).getLong(KEY_LOCATION_MIN_TIME, DEFAULT_MIN_TIME_MS);
    }

    public static boolean hasPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Start (or nudge) the service at the stored pace. */
    public static void start(Context context, long minTimeMs, float minDistanceM) {
        Intent intent = new Intent(context, JawnLocationService.class).setAction(ACTION_START);
        if (minTimeMs > 0) intent.putExtra(EXTRA_MIN_TIME_MS, minTimeMs);
        if (minDistanceM >= 0) intent.putExtra(EXTRA_MIN_DISTANCE_M, minDistanceM);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Start only when the person has already turned the service on. */
    public static void ensureStarted(Context context) {
        if (!isEnabled(context)) return;
        start(context,
                prefs(context).getLong(KEY_LOCATION_MIN_TIME, DEFAULT_MIN_TIME_MS),
                prefs(context).getFloat(KEY_LOCATION_MIN_DISTANCE, DEFAULT_MIN_DISTANCE_M));
    }

    public static void stop(Context context) {
        prefs(context).edit().putBoolean(KEY_LOCATION_ON, false).apply();
        cancelWake(context);
        clearReady(context);
        context.stopService(new Intent(context, JawnLocationService.class));
    }

    /** Ask for one fresh GPS fix now. The periodic listener keeps its own pace;
     *  this is the on-demand sample an appointment start/stop makes. */
    public static void sample(Context context) {
        Intent intent = new Intent(context, JawnLocationService.class).setAction(ACTION_SAMPLE);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Put back the wake-up triggers another in-process sensor user displaced.
     *  The DeviceService snapshot/read arms triggers and cancels them when it
     *  finishes, and the platform allows one trigger listener per sensor, so the
     *  service's listener can be replaced; a one-shot trigger only re-arms in
     *  its own callback, so it would otherwise stay dead until a restart. Posted
     *  to the service's main thread and a no-op when the service is not running. */
    public static void rearmTriggers(Context context) {
        JawnLocationService service = instance;
        if (service == null) return;
        final Handler handler = service.mainHandler;
        if (handler == null) return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                service.rearmMotionTriggers();
            }
        });
    }

    /** Give up the wake-up triggers so another in-process reader can arm them.
     *  The platform allows one trigger listener per sensor, and DeviceService
     *  arms the same three, so without this its request answers false for as
     *  long as the motion watch holds them - which is always, at rest. The
     *  listeners stay in the map and rearmTriggers() puts them back.
     *  Synchronous on purpose: the caller arms straight after, so a posted
     *  release would race the request. A no-op when the service is not running. */
    public static void releaseTriggers(Context context) {
        JawnLocationService service = instance;
        if (service == null) return;
        service.releaseMotionTriggers();
    }

    private void releaseMotionTriggers() {
        if (sensorManager == null) return;
        synchronized (triggerListeners) {
            for (Map.Entry<Sensor, TriggerEventListener> entry : triggerListeners.entrySet()) {
                try {
                    sensorManager.cancelTriggerSensor(entry.getValue(), entry.getKey());
                } catch (Exception ignored) {
                    // Whatever could not be cancelled cannot be cancelled later.
                }
            }
        }
    }

    // ------------------------------------------------------- scheduled wake

    /**
     * Arm the next short wake. It is one-shot and re-armed by the receiver each
     * time, so the interval can change without a stale alarm. The interval is the
     * GPS pace, clamped to a sane range. An exempt app may use an exact alarm;
     * otherwise an allow-while-idle alarm still gets through Doze.
     */
    public static void scheduleWake(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pending = alarmIntent(context, PendingIntent.FLAG_UPDATE_CURRENT);
        if (pending == null) return;
        long interval = restingPaceMs(context);
        if (interval < 60_000L) interval = 60_000L;
        if (interval > 30 * 60_000L) interval = 30 * 60_000L;
        long at = System.currentTimeMillis() + interval;
        try {
            if (Build.VERSION.SDK_INT >= 23 && wakeIsExempt(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pending);
            }
        } catch (Exception e) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } catch (Exception ignored) {
            }
        }
    }

    public static void cancelWake(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pending = alarmIntent(context, PendingIntent.FLAG_NO_CREATE);
        if (pending != null) am.cancel(pending);
    }

    /** The app side of the handshake: a fresh wake_ready tells the Perl tree it
     *  may release the permanent Termux wake lock. */
    public static void touchReady(Context context) {
        File dir = new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president");
        if (!dir.exists() && !dir.mkdirs()) return;
        File file = new File(dir, "wake_ready");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            // The handshake is what lets the phone sleep; a silent failure here
            // would look like a scheduler that never armed. Leave a trace.
            android.util.Log.w("JawnWake", "touchReady failed at " + file.getAbsolutePath(), e);
        }
    }

    public static void clearReady(Context context) {
        File dir = new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president");
        File file = new File(dir, "wake_ready");
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static PendingIntent alarmIntent(Context context, int flags) {
        Intent intent = new Intent(context, JawnScheduledWakeReceiver.class)
                .setAction(JawnScheduledWakeReceiver.ACTION_WAKE);
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, 0, intent, flags);
    }

    private static boolean wakeIsExempt(Context context) {
        if (Build.VERSION.SDK_INT < 23) return false;
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    /** True while a one-shot fresh GPS request has not yet landed or timed out. */
    public static boolean fixPending() {
        return fixPending;
    }

    /** The latest fix as JSON, or "" when the service has never had one. */
    public static String latest() {
        String memory = latestJson;
        if (memory != null && !memory.isEmpty()) return memory;
        File file = fixFile();
        if (file == null || !file.exists()) return "";
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) Math.min(file.length(), 65536)];
            int read = in.read(buffer);
            if (read <= 0) return "";
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** A small JSON status for the page and for troubleshooting. */
    public static String status(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("running", running);
            out.put("enabled", isEnabled(context));
            out.put("permission", hasPermission(context));
            out.put("provider", "gps");
            LocationManager lm = (LocationManager) context.getSystemService(LOCATION_SERVICE);
            out.put("gps_enabled", lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
            out.put("min_time_ms", prefs(context).getLong(KEY_LOCATION_MIN_TIME, DEFAULT_MIN_TIME_MS));
            out.put("min_distance_m", prefs(context).getFloat(KEY_LOCATION_MIN_DISTANCE, DEFAULT_MIN_DISTANCE_M));
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    // --------------------------------------------------------------- service

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            prefs(this).edit().putBoolean(KEY_LOCATION_ON, false).apply();
            stopUpdates();
            stopMotionWatch();
            cancelFixPending();
            cancelWake(this);
            clearReady(this);
            JawnGeofenceManager.clear(this);
            publish("stopped", null, 0, 0);
            running = false;
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_SAMPLE.equals(action)) {
            // A start/stop in the manager wants a place now, not the one from
            // the last beat. The periodic listener stays; this asks once more.
            prefs(this).edit().putBoolean(KEY_LOCATION_ON, true).apply();
            running = true;
            startForegroundCompat("GPS sample");
            startMotionWatch();
            startUpdates();
            JawnGeofenceManager.sync(this);
            scheduleWake(this);
            touchReady(this);
            return START_STICKY;
        }

        // A null intent is Android restarting the service; the stored choice is
        // the authority, exactly like the tailnet service.
        boolean wanted = ACTION_START.equals(action)
                || (intent == null && isEnabled(this));
        if (!wanted) {
            stopSelf();
            return START_NOT_STICKY;
        }

        prefs(this).edit().putBoolean(KEY_LOCATION_ON, true).apply();
        if (intent != null) {
            long minTime = intent.getLongExtra(EXTRA_MIN_TIME_MS, -1);
            float minDistance = intent.getFloatExtra(EXTRA_MIN_DISTANCE_M, -1);
            SharedPreferences.Editor edit = prefs(this).edit();
            if (minTime > 0) edit.putLong(KEY_LOCATION_MIN_TIME, minTime);
            if (minDistance >= 0) edit.putFloat(KEY_LOCATION_MIN_DISTANCE, minDistance);
            edit.apply();
        }

        running = true;
        startForegroundCompat("GPS starting");
        startMotionWatch();
        startUpdates();
        JawnGeofenceManager.sync(this);
        scheduleWake(this);
        touchReady(this);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        running = false;
        stopUpdates();
        stopMotionWatch();
        cancelFixPending();
        publish("stopped", null, 0, 0);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- updates

    private void startUpdates() {
        if (locationManager == null) {
            publish("unavailable", null, 0, 0);
            return;
        }
        if (!hasPermission(this)) {
            publish("permission", null, 0, 0);
            updateNotification("Location permission needed");
            return;
        }
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            publish("disabled", null, 0, 0);
            updateNotification("GPS is off");
            return;
        }
        long minTime = restingPaceMs(this);
        currentMinTimeMs = minTime;
        boolean fast = minTime > 0 && minTime <= FAST_PACE_MS;

        if (fast && !updatesOn) {
            float minDistance = prefs(this).getFloat(KEY_LOCATION_MIN_DISTANCE, DEFAULT_MIN_DISTANCE_M);
            try {
                Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (last != null) publish("fix", last, satellitesUsed, satellitesInView);
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTime, minDistance,
                        locationListener, Looper.getMainLooper());
                updatesOn = true;
                if (last == null) {
                    publish("searching", null, 0, 0);
                    updateNotification("Waiting for a GPS fix");
                }
            } catch (SecurityException e) {
                publish("permission", null, 0, 0);
                updateNotification("Location permission needed");
                return;
            } catch (Exception e) {
                publish("error", null, 0, 0);
                updateNotification("GPS error");
                return;
            }

            try {
                if (Build.VERSION.SDK_INT >= 24) {
                    locationManager.registerGnssStatusCallback(gnssCallback,
                            new Handler(Looper.getMainLooper()));
                }
            } catch (Exception ignored) {
                // satellites are a nicety; the fix itself is what matters
            }
        }
        else if (!fast && updatesOn) {
            // The pace lengthened (or the app stopped asking): the scheduled
            // wake drives the fix now, and the GNSS engine can rest between.
            stopUpdates();
        }
        else if (!fast) {
            long minutes = Math.max(1L, minTime / 60000L);
            updateNotification("Checks every " + minutes + " min");
        }
        // Ask once now. A cold start otherwise waits for the first periodic slot,
        // which can be the whole navigation interval; while resting, the
        // scheduled wake is the only other opportunity.
        requestFreshFix();
    }

    private void stopUpdates() {
        if (locationManager != null) {
            try {
                locationManager.removeUpdates(locationListener);
            } catch (Exception ignored) {
            }
            try {
                if (Build.VERSION.SDK_INT >= 24) locationManager.unregisterGnssStatusCallback(gnssCallback);
            } catch (Exception ignored) {
            }
        }
        updatesOn = false;
    }

    /** One fresh fix for an on-demand sample. On API 30+ this is a real current
     *  location request; older builds use a single update, which may hand back
     *  the provider's last known fix until a new one arrives. The page checks the
     *  fix's timestamp, so a cached answer cannot be mistaken for a fresh one. */
    private void requestFreshFix() {
        if (locationManager == null || !hasPermission(this)) return;
        fixPending = true;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(fixTimeout);
            mainHandler.postDelayed(fixTimeout, FIX_TIMEOUT_MS);
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                locationManager.getCurrentLocation(LocationManager.GPS_PROVIDER, null, getMainExecutor(),
                        new java.util.function.Consumer<Location>() {
                            @Override
                            public void accept(Location location) {
                                if (location != null
                                        && LocationManager.GPS_PROVIDER.equals(location.getProvider())) {
                                    publish("fix", location, satellitesUsed, satellitesInView);
                                }
                            }
                        });
            } else {
                locationManager.requestSingleUpdate(LocationManager.GPS_PROVIDER, locationListener,
                        Looper.getMainLooper());
            }
        } catch (Exception ignored) {
            // no fix is a normal answer indoors; the page falls back or records none
            fixPending = false;
        }
    }

    private void cancelFixPending() {
        fixPending = false;
        if (mainHandler != null) mainHandler.removeCallbacks(fixTimeout);
    }

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location == null) return;
            // A provider other than gps must never be published as the place.
            if (!LocationManager.GPS_PROVIDER.equals(location.getProvider())) return;
            publish("fix", location, satellitesUsed, satellitesInView);
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
        }

        @Override
        public void onProviderEnabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) startUpdates();
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) publish("disabled", null, 0, 0);
        }
    };

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            if (status == null) return;
            int inView = status.getSatelliteCount();
            int used = 0;
            for (int i = 0; i < inView; i++) {
                if (status.usedInFix(i)) used++;
            }
            satellitesInView = inView;
            satellitesUsed = used;
        }
    };

    // ----------------------------------------------------------------- output

    private void publish(String status, Location location, int satsUsed, int satsInView) {
        JSONObject out = new JSONObject();
        try {
            out.put("provider", "gps");
            out.put("status", status);
            out.put("sampled", System.currentTimeMillis());
            out.put("source", "jawn-location-service");
            if (location != null) {
                long age = 0;
                try {
                    age = Math.max(0L,
                            (SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000L);
                } catch (Exception ignored) {
                }
                out.put("latitude", location.getLatitude());
                out.put("longitude", location.getLongitude());
                if (location.hasAltitude()) out.put("altitude", location.getAltitude());
                if (location.hasAccuracy() && !Float.isNaN(location.getAccuracy())) {
                    out.put("accuracy", round(location.getAccuracy(), 2));
                }
                if (location.hasSpeed() && !Float.isNaN(location.getSpeed())) {
                    out.put("speed", round(location.getSpeed(), 2));
                }
                if (location.hasBearing() && !Float.isNaN(location.getBearing())) {
                    out.put("bearing", round(location.getBearing(), 1));
                }
                out.put("time", location.getTime());
                out.put("elapsedMs", age);
            }
            if (satsUsed > 0) out.put("satellites", satsUsed);
            if (satsInView > 0) out.put("satellites_in_view", satsInView);
        } catch (Exception ignored) {
            return;
        }
        write(out.toString());
        if ("fix".equals(status)) {
            if (location != null) {
                // A fresh GPS fix landed: movement is now accounted for and no
                // one-shot request is still in flight.
                movedSinceFix = false;
                cancelFixPending();
            }
            String accuracy = out.optDouble("accuracy", -1) >= 0
                    ? Math.round(out.optDouble("accuracy")) + " m" : "a fix";
            updateNotification("GPS " + accuracy);
        }
    }

    // ------------------------------------------------------------ still / motion

    /** Read and validate the last GPS fix in ~/.president/location.json, or null. */
    private static JSONObject readPriorFix() {
        File file = fixFile();
        if (file == null || !file.exists()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) Math.min(file.length(), 65536)];
            int read = in.read(buffer);
            if (read <= 0) return null;
            JSONObject prior = new JSONObject(new String(buffer, 0, read, StandardCharsets.UTF_8));
            if (!"gps".equals(prior.optString("provider"))) return null;
            if (!"fix".equals(prior.optString("status"))) return null;
            if (!prior.has("latitude") || !prior.has("longitude")) return null;
            double lat = prior.optDouble("latitude", Double.NaN);
            double lon = prior.optDouble("longitude", Double.NaN);
            if (Double.isNaN(lat) || Double.isInfinite(lat)
                    || Double.isNaN(lon) || Double.isInfinite(lon)) return null;
            if (lat < -90 || lat > 90 || lon < -180 || lon > 180) return null;
            long fixTime = prior.optLong("fix_time", prior.optLong("time", 0L));
            if (fixTime <= 0) return null;
            return prior;
        } catch (Exception e) {
            return null;
        }
    }

    /** The server's hold: ~/.president/gps_hold, or null when absent/invalid.
     *
     *  {@code at} is the fix time the hold was computed against and
     *  {@code until} is when it stops applying; both are epoch milliseconds.
     *  Only those two are required here - the rest is for the server's own
     *  decision, not for the phone's. */
    private static JSONObject readHold() {
        File dir = new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president");
        File file = new File(dir, "gps_hold");
        if (!file.exists()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) Math.min(file.length(), 65536)];
            int read = in.read(buffer);
            if (read <= 0) return null;
            JSONObject hold = new JSONObject(new String(buffer, 0, read, StandardCharsets.UTF_8));
            if (!(hold.opt("until") instanceof Number)) return null;
            if (!(hold.opt("at") instanceof Number)) return null;
            return hold;
        } catch (Exception e) {
            return null;
        }
    }

    /** Should the resting beat ask for a fresh GPS fix? */
    private boolean needsFreshFix() {
        if (!motionWatchActive) return true; // no motion sensor: current behavior
        JSONObject prior = readPriorFix();
        if (prior == null) return true;
        long fixTime = prior.optLong("fix_time", prior.optLong("time", 0L));
        long now = System.currentTimeMillis();
        if (fixTime <= 0) return true;
        // Absolute drift guard: never overridden by a server hold.
        if (now - fixTime > STILL_REFIX_MS) return true;
        if (!movedSinceFix) return false;
        // Motion happened, but the server says this fix already accounts for it
        // (the person is inside a plate's radius, or on a route). Publish the
        // still heartbeat instead of powering GNSS.
        JSONObject hold = readHold();
        if (hold != null) {
            long until = hold.optLong("until", 0L);
            long at = hold.optLong("at", 0L);
            if (until > now && at >= fixTime - 5000L) return false;
        }
        return true;
    }

    /** Publish a still heartbeat that reuses the last valid GPS fix without
     *  powering GNSS. The original fix time is kept (never falsified). */
    private void publishStill(JSONObject prior) {
        long now = System.currentTimeMillis();
        long fixTime = prior.optLong("fix_time", prior.optLong("time", 0L));
        long age = Math.max(0L, now - fixTime);
        JSONObject out = new JSONObject();
        try {
            out.put("provider", "gps");
            out.put("status", "fix");
            out.put("sampled", now);
            out.put("source", "jawn-location-service");
            out.put("latitude", prior.getDouble("latitude"));
            out.put("longitude", prior.getDouble("longitude"));
            if (prior.has("altitude") && !prior.isNull("altitude")) out.put("altitude", prior.opt("altitude"));
            if (prior.has("accuracy") && !prior.isNull("accuracy")) out.put("accuracy", prior.opt("accuracy"));
            if (prior.has("speed") && !prior.isNull("speed")) out.put("speed", prior.opt("speed"));
            if (prior.has("bearing") && !prior.isNull("bearing")) out.put("bearing", prior.opt("bearing"));
            if (prior.has("satellites")) out.put("satellites", prior.optInt("satellites"));
            if (prior.has("satellites_in_view")) out.put("satellites_in_view", prior.optInt("satellites_in_view"));
            out.put("time", fixTime);
            out.put("fix_time", fixTime);
            out.put("fix_age_ms", age);
            out.put("elapsedMs", age);
            out.put("still", true);
        } catch (Exception ignored) {
            return;
        }
        write(out.toString());
        long minutes = age / 60000L;
        updateNotification("GPS still - fix " + minutes + " min old");
    }

    private void rearmMotionTriggers() {
        if (sensorManager == null || !motionWatchStarted) return;
        synchronized (triggerListeners) {
            for (Map.Entry<Sensor, TriggerEventListener> entry : triggerListeners.entrySet()) {
                try {
                    sensorManager.requestTriggerSensor(entry.getValue(), entry.getKey());
                } catch (Exception ignored) {
                    // Best effort: whatever the hardware accepts stays armed.
                }
            }
        }
    }

    private void startMotionWatch() {
        if (motionWatchStarted) return;
        motionWatchStarted = true;
        motionWatchActive = false;
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensorManager == null) return;
        // Wake-up trigger sensors, numeric constants: significant motion (17),
        // tilt detector (22), pick-up gesture (25, API 21+).
        int[] triggerTypes = {17, 22, Build.VERSION.SDK_INT >= 21 ? 25 : -1};
        for (int type : triggerTypes) {
            if (type < 0) continue;
            try {
                final Sensor sensor = sensorManager.getDefaultSensor(type);
                if (sensor == null) continue;
                final TriggerEventListener listener = new TriggerEventListener() {
                    @Override
                    public void onTrigger(TriggerEvent event) {
                        movedSinceFix = true;
                        // Re-arm this trigger; no wake lock or GPS power here.
                        try {
                            SensorManager sm = sensorManager;
                            if (sm != null) sm.requestTriggerSensor(this, sensor);
                        } catch (Exception ignored) {
                        }
                    }
                };
                if (sensorManager.requestTriggerSensor(listener, sensor)) {
                    synchronized (triggerListeners) {
                        armedTriggers.add(sensor);
                        triggerListeners.put(sensor, listener);
                    }
                    motionWatchActive = true;
                }
            } catch (Exception ignored) {
                // Best effort: continue with whatever motion sensors work.
            }
        }
        // Optional step counter (needs ACTIVITY_RECOGNITION on API 29+).
        try {
            Sensor step = sensorManager.getDefaultSensor(19);
            if (step != null) {
                boolean allowed = Build.VERSION.SDK_INT < 29
                        || ContextCompat.checkSelfPermission(this,
                        Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
                if (allowed) {
                    stepListener = new SensorEventListener() {
                        @Override
                        public void onSensorChanged(SensorEvent event) {
                            movedSinceFix = true;
                        }

                        @Override
                        public void onAccuracyChanged(Sensor sensor, int accuracy) {
                        }
                    };
                    if (sensorManager.registerListener(stepListener, step,
                            SensorManager.SENSOR_DELAY_NORMAL, mainHandler)) {
                        stepRegistered = true;
                        motionWatchActive = true;
                    }
                }
            }
        } catch (SecurityException ignored) {
        } catch (Exception ignored) {
        }
    }

    private void stopMotionWatch() {
        if (sensorManager != null) {
            synchronized (triggerListeners) {
                for (Map.Entry<Sensor, TriggerEventListener> entry : triggerListeners.entrySet()) {
                    try {
                        sensorManager.cancelTriggerSensor(entry.getValue(), entry.getKey());
                    } catch (Exception ignored) {
                    }
                }
            }
            if (stepRegistered && stepListener != null) {
                try {
                    sensorManager.unregisterListener(stepListener);
                } catch (Exception ignored) {
                }
            }
        }
        synchronized (triggerListeners) {
            armedTriggers.clear();
            triggerListeners.clear();
        }
        stepListener = null;
        stepRegistered = false;
        motionWatchActive = false;
        motionWatchStarted = false;
    }

    private static double round(float value, int places) {
        double scale = Math.pow(10, places);
        return Math.round(value * scale) / scale;
    }

    private void write(String json) {
        latestJson = json;
        File file = fixFile();
        if (file == null) return;
        File temp = new File(file.getParentFile(), "location.json.tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
            if (!temp.renameTo(file)) {
                try (FileOutputStream direct = new FileOutputStream(file)) {
                    direct.write(json.getBytes(StandardCharsets.UTF_8));
                }
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        } catch (Exception ignored) {
            // A full disk must not take the service down.
        }
    }

    private static File fixFile() {
        File dir = new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president");
        if (!dir.exists() && !dir.mkdirs()) return null;
        return new File(dir, "location.json");
    }

    /** Re-read the resting pace and retune the listener if the pool moved
     *  while the service was already running. */
    public static void retunePace() {
        JawnLocationService service = instance;
        if (service != null) service.retuneUpdates();
    }

    /** One fresh fix for the scheduled wake. The service usually outlives the
     *  receiver; if Android reclaimed it, bring it back at the stored pace. */
    public static void wakeFix(Context context) {
        JawnLocationService service = instance;
        if (service == null) {
            ensureStarted(context);
            return;
        }
        // The saved-place file may have moved since the last beat; sync() itself
        // checks the mtime/hash and no-ops unless it changed (and at most once a
        // minute).
        JawnGeofenceManager.sync(context);
        long minTime = restingPaceMs(context);
        boolean fast = minTime > 0 && minTime <= FAST_PACE_MS;
        if (fast || service.updatesOn) {
            service.requestFreshFix();
            return;
        }
        if (service.needsFreshFix()) {
            service.requestFreshFix();
            return;
        }
        JSONObject prior = readPriorFix();
        if (prior != null) {
            service.publishStill(prior);
        } else {
            service.requestFreshFix();
        }
    }

    private void retuneUpdates() {
        if (locationManager == null) return;
        JawnGeofenceManager.sync(this);
        long minTime = restingPaceMs(this);
        boolean fast = minTime > 0 && minTime <= FAST_PACE_MS;
        // Nothing to do when the listener state already matches the pace.
        if (fast == updatesOn && (!fast || minTime == currentMinTimeMs)) return;
        stopUpdates();
        startUpdates();
    }

    // ---------------------------------------------------------- notification

    	private void startForegroundCompat(String text) {
    		Notification notification = notification(text);
    		if (Build.VERSION.SDK_INT >= 29 && hasPermission(this)) {
    			startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
    		} else {
    			startForeground(NOTIF_ID, notification);
    		}
    	}

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            //noinspection deprecation
            stopForeground(true);
        }
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, JawnDashboardActivity.class);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, JawnLocationService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.jawn_logo)
                .setContentTitle("JawnOS GPS")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openIntent)
                .addAction(0, "Stop", stopIntent)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, notification(text));
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "JawnOS GPS", NotificationManager.IMPORTANCE_LOW));
        }
    }
}
