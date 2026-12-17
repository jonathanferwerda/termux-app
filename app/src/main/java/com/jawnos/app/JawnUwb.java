package com.jawnos.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.ranging.RangingConfig;
import android.ranging.RangingData;
import android.ranging.RangingDevice;
import android.ranging.RangingManager;
import android.ranging.RangingMeasurement;
import android.ranging.RangingPreference;
import android.ranging.RangingSession;
import android.ranging.raw.RawInitiatorRangingConfig;
import android.ranging.raw.RawRangingDevice;
import android.ranging.raw.RawResponderRangingConfig;
import android.ranging.uwb.UwbAddress;
import android.ranging.uwb.UwbComplexChannel;
import android.ranging.uwb.UwbRangingParams;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * UWB presence and one guarded ranging session.
 *
 * <p>UWB is rare hardware: most phones have none, and Android only exposes an
 * app-facing UWB ranging API in {@code android.ranging} from API 36. So every
 * answer here is gated. A phone without the radio, or below API 36, gets
 * {@code supported:false} and no service call - the bridge never loads a
 * ranging class it cannot use.
 *
 * <p>{@link #status()} reads the system {@code UwbManager} (a system service
 * and a system API, absent from the public SDK) by reflection. Its hardware
 * fact comes from {@code PackageManager.FEATURE_UWB}, so a blocked hidden API
 * still leaves a truthful {@code supported} and an empty capability map rather
 * than an exception.
 *
 * <p>A session is raw UWB DS-TWR on channel 9, preamble index 10, unicast:
 * {@code controller} is the initiator and {@code controlee} the responder. Both
 * sides need the same session id, channel, preamble and config, so this is a
 * deliberate one-session-at-a-time switch, not a discovery protocol. The peer
 * address is supplied by the caller and is never logged. Results (distance,
 * azimuth, elevation, confidence) stay in memory, are returned by
 * {@code uwb.range_status}, and only wake the house once at the start of a
 * session and then at most every 30 seconds.
 */
public class JawnUwb {

    private static final String LOG_TAG = "JawnUwb";
    /** android.ranging is public API from 36; API 31-35 hardware has no app face. */
    static final int RANGING_SDK = 36;
    private static final String FEATURE_UWB = PackageManager.FEATURE_UWB;
    private static final String PERMISSION_UWB_RANGING = "android.permission.UWB_RANGING";
    private static final String PERMISSION_RANGING = "android.permission.RANGING";
    private static final String SERVICE_UWB = "uwb";
    private static final int DEFAULT_SESSION_ID = 1;
    /** DS-TWR on channel 9 with preamble 10: the shape the platform sample uses. */
    private static final int UWB_CHANNEL = 9;
    private static final int UWB_PREAMBLE_INDEX = 10;
    private static final long NOTIFY_EVERY_MS = 30000;

    /** The system UwbManager's capability getters, in the order the house reads them. */
    private static final String[] CAPABILITY_GETTERS = {
        "getMaxRangingSessionNumber", "getMaxRangingMeasurementNumber",
        "getMaxUwbAddressLength", "getMinUwbSlotDuration", "getMaxUwbSlotDuration",
        "getSupportedChannelNumber", "getSupportedPreambleIndexNumber",
        "getSupportedRangingUpdateRate", "getSupportedDeviceRoleNumber",
        "getSupportedMultiNodeModeNumber", "getSupportedRangingTimeStructNumber",
        "getSupportedHoppingModeNumber", "getSupportedScheduleModeNumber",
        "getSupportedResultReportConfigNumber", "getSupportedSessionKeyLength",
        "getSupportedSubSessionKeyLength", "getSupportedUwbConfigIdNumber",
        "getSupportedAoaNumber",
    };

    private final Context app;
    private Ranger ranger;
    private JSONObject last;
    private String lastError = "";
    private String role = "";
    private String state = "idle";
    private int sessionId = DEFAULT_SESSION_ID;
    private int results;
    private long startedAt;
    private long lastNotify;

    public JawnUwb(Context context) {
        app = context == null ? null : context.getApplicationContext();
    }

    /**
     * What the radio can do. Never throws and never opens a session: a device
     * with no UWB service still answers {@code supported:false}.
     */
    public JSONObject status() {
        JSONObject out = new JSONObject();
        Object manager = uwbManager();
        try {
            out.put("supported", hasHardware());
            out.put("api", Build.VERSION.SDK_INT);
            out.put("ranging_api", Build.VERSION.SDK_INT >= RANGING_SDK);
            out.put("uwb_service", manager != null);
            out.put("enabled", adapterEnabled(manager));
            out.put("adapter_state", adapterState(manager));
            out.put("capabilities", capabilities(manager));
            out.put("permission_uwb_ranging", granted(PERMISSION_UWB_RANGING));
            out.put("permission_ranging", granted(PERMISSION_RANGING));
            out.put("session", sessionJson());
        } catch (Throwable t) {
            Log.w(LOG_TAG, "status could not be assembled", t);
        }
        return out;
    }

    /** {@code uwb.range_status}: the status plus the live session's last reading. */
    public JSONObject rangeStatus() {
        return status();
    }

    /**
     * Start one raw UWB session. Args: {@code role} ("controller" or
     * "controlee", default controller), {@code address} (the peer's short or
     * extended UWB address in hex) and optional {@code session_id}.
     */
    public synchronized JSONObject start(JSONObject args) {
        JSONObject out = new JSONObject();
        JSONObject input = args == null ? new JSONObject() : args;
        boolean hardware = hasHardware();
        try {
            out.put("supported", hardware);
            if (!hardware) {
                out.put("error", "unsupported");
                return out;
            }
            if (Build.VERSION.SDK_INT < RANGING_SDK) {
                out.put("error", "unsupported");
                out.put("reason", "ranging_api_needs_" + RANGING_SDK);
                return out;
            }
            if (!granted(PERMISSION_RANGING)) {
                out.put("error", "permission_denied");
                out.put("permission", PERMISSION_RANGING);
                return out;
            }
            byte[] peer = JawnUwbSpec.parseAddress(input.optString("address", ""));
            if (peer == null) {
                out.put("error", "address_invalid");
                return out;
            }
            String wanted = input.optString("role", "controller").trim().toLowerCase(Locale.ROOT);
            boolean controller = !"controlee".equals(wanted) && !"responder".equals(wanted);
            int session = input.optInt("session_id", DEFAULT_SESSION_ID);
            if (session <= 0) session = DEFAULT_SESSION_ID;

            stopLocked();
            Ranger next = new Ranger(this, controller, peer, session);
            ranger = next;
            this.sessionId = session;
            role = controller ? "controller" : "controlee";
            results = 0;
            last = null;
            lastError = "";
            lastNotify = 0;
            startedAt = System.currentTimeMillis();
            state = "starting";
            try {
                next.open();
            } catch (Throwable t) {
                ranger = null;
                next.close();
                state = "error";
                lastError = reason(t);
                out.put("started", false);
                out.put("error", lastError);
                return out;
            }
            out.put("started", true);
            out.put("role", role);
            out.put("session_id", session);
            out.put("channel", UWB_CHANNEL);
            out.put("preamble_index", UWB_PREAMBLE_INDEX);
        } catch (Throwable t) {
            state = "error";
            lastError = reason(t);
            try {
                out.put("started", false);
                out.put("error", lastError);
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** Close the session and keep the last reading for the caller. */
    public synchronized JSONObject stop() {
        JSONObject out = new JSONObject();
        boolean running = ranger != null;
        JSONObject reading = last;
        int count = results;
        stopLocked();
        try {
            out.put("supported", hasHardware());
            out.put("stopped", running);
            out.put("results", count);
            out.put("last", reading == null ? JSONObject.NULL : reading);
        } catch (Throwable ignored) { }
        return out;
    }

    /** Caller holds the lock. */
    private void stopLocked() {
        Ranger old = ranger;
        ranger = null;
        if (old != null) old.close();
        state = "idle";
    }

    private synchronized JSONObject sessionJson() {
        JSONObject session = new JSONObject();
        try {
            session.put("state", state);
            session.put("running", ranger != null);
            session.put("role", role);
            session.put("session_id", sessionId);
            session.put("results", results);
            session.put("started_at", startedAt);
            session.put("error", lastError);
            session.put("last", last == null ? JSONObject.NULL : last);
        } catch (Throwable ignored) { }
        return session;
    }

    // --- callbacks from the ranging executor --------------------------------

    void noteState(String next) {
        synchronized (this) { state = next; }
    }

    void noteFailure(String code) {
        synchronized (this) {
            lastError = code;
            state = "error";
        }
    }

    /** The reading is built in {@link Ranger}, so this class names no API 36 type. */
    void noteReading(JSONObject reading) {
        long now = System.currentTimeMillis();
        boolean tellHouse;
        synchronized (this) {
            last = reading;
            results++;
            state = "ranging";
            tellHouse = results == 1 || now - lastNotify >= NOTIFY_EVERY_MS;
            if (tellHouse) lastNotify = now;
        }
        if (tellHouse && app != null) JawnPhoneBridge.notifyHouse(app, "uwb");
    }

    // --- the device-gated part ----------------------------------------------

    private boolean hasHardware() {
        if (app == null) return false;
        try {
            return app.getPackageManager().hasSystemFeature(FEATURE_UWB);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean granted(String permission) {
        if (app == null) return false;
        try {
            return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object uwbManager() {
        if (app == null || Build.VERSION.SDK_INT < 31) return null;
        try {
            return app.getSystemService(SERVICE_UWB);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * UwbManager and UwbAdapterState are system APIs, so the public SDK has no
     * type for them. Every lookup is reflection and every miss is harmless.
     */
    private static Object call(Object target, String name) {
        if (target == null) return null;
        try {
            Method method = target.getClass().getMethod(name);
            try { method.setAccessible(true); } catch (Throwable ignored) { }
            return method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer intCall(Object target, String name) {
        Object value = call(target, name);
        return value instanceof Integer ? (Integer) value : null;
    }

    private static boolean adapterEnabled(Object manager) {
        if (manager == null) return false;
        Object direct = call(manager, "isUwbEnabled");
        if (direct instanceof Boolean) return ((Boolean) direct).booleanValue();
        Object adapter = call(manager, "getAdapterState");
        Object enabled = call(adapter, "isEnabled");
        if (enabled instanceof Boolean) return ((Boolean) enabled).booleanValue();
        return "active".equals(stateName(adapter, intCall(adapter, "getState")));
    }

    private static String adapterState(Object manager) {
        if (manager == null) return "unavailable";
        Object adapter = call(manager, "getAdapterState");
        String named = stateName(adapter, intCall(adapter, "getState"));
        if (named != null) return named;
        Object enabled = call(adapter, "isEnabled");
        if (enabled instanceof Boolean) {
            return ((Boolean) enabled).booleanValue() ? "active" : "inactive";
        }
        Object direct = call(manager, "isUwbEnabled");
        if (direct instanceof Boolean) {
            return ((Boolean) direct).booleanValue() ? "active" : "inactive";
        }
        return "unknown";
    }

    /** UwbAdapterState.STATE_ACTIVE is the name, not a magic 1. */
    private static String stateName(Object target, Integer value) {
        if (target == null || value == null) return null;
        try {
            for (Field field : target.getClass().getFields()) {
                if (!Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType() != int.class) continue;
                String name = field.getName();
                if (!name.startsWith("STATE_")) continue;
                if (field.getInt(null) != value.intValue()) continue;
                return name.substring("STATE_".length()).toLowerCase(Locale.ROOT);
            }
        } catch (Throwable ignored) { }
        return "state_" + value;
    }

    private static JSONObject capabilities(Object manager) {
        JSONObject out = new JSONObject();
        try {
            out.put("source", "android.uwb");
            Object caps = call(manager, "getUwbCapabilities");
            if (caps == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            for (String getter : CAPABILITY_GETTERS) {
                Object value = call(caps, getter);
                if (value == null) continue;
                String key = getter.substring(3);
                key = Character.toLowerCase(key.charAt(0)) + key.substring(1);
                out.put(key, value);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /** Short machine codes only: an exception message can carry the address. */
    private static String reason(Throwable t) {
        if (t instanceof SecurityException) return "permission_denied";
        if (t instanceof NoClassDefFoundError) return "unsupported";
        if (t instanceof IllegalArgumentException) return "params_rejected";
        if (t instanceof IllegalStateException) return "ranging_unavailable";
        if (t == null) return "unknown";
        String name = t.getClass().getSimpleName();
        return name == null || name.isEmpty() ? "unknown" : "failed_" + name;
    }

    /**
     * The API 36 ranging session. This class is only loaded on a device at
     * {@link #RANGING_SDK}, so a phone below it never resolves a type from
     * {@code android.ranging}.
     */
    private static final class Ranger implements RangingSession.Callback {

        private final JawnUwb owner;
        private final boolean controller;
        private final byte[] peer;
        private final int sessionId;
        private RangingSession session;
        private CancellationSignal cancel;
        private ExecutorService executor;
        /** Cleared by close(): a late callback must not reopen the state. */
        private volatile boolean active = true;

        Ranger(JawnUwb owner, boolean controller, byte[] peer, int sessionId) {
            this.owner = owner;
            this.controller = controller;
            this.peer = peer;
            this.sessionId = sessionId;
        }

        void open() {
            RangingManager manager = (RangingManager)
                owner.app.getSystemService(RangingManager.class);
            if (manager == null) throw new IllegalStateException("ranging service missing");
            executor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "jawn-uwb");
                thread.setDaemon(true);
                return thread;
            });
            session = manager.createRangingSession(executor, this);
            if (session == null) throw new IllegalStateException("no ranging session");

            // The controller ranges the address it was given. The controlee
            // listens on that same address as its own; its peer address is not
            // used for a responder, but the parameters require one.
            UwbAddress target = UwbAddress.fromBytes(peer);
            UwbAddress local = controller
                ? UwbAddress.createRandomShortAddress()
                : target;
            UwbAddress remote = controller
                ? target
                : UwbAddress.createRandomShortAddress();

            UwbRangingParams params = new UwbRangingParams.Builder(
                    sessionId, UwbRangingParams.CONFIG_UNICAST_DS_TWR, local, remote)
                    .setComplexChannel(new UwbComplexChannel.Builder()
                        .setChannel(UWB_CHANNEL)
                        .setPreambleIndex(UWB_PREAMBLE_INDEX)
                        .build())
                    .build();

            RawRangingDevice device = new RawRangingDevice.Builder()
                    .setRangingDevice(new RangingDevice.Builder()
                        .setUuid(JawnUwbSpec.peerUuid(peer))
                        .build())
                    .setUwbRangingParams(params)
                    .build();

            RangingConfig config = controller
                ? new RawInitiatorRangingConfig.Builder().addRawRangingDevice(device).build()
                : new RawResponderRangingConfig.Builder().setRawRangingDevice(device).build();

            RangingPreference preference = new RangingPreference.Builder(
                    controller ? RangingPreference.DEVICE_ROLE_INITIATOR
                               : RangingPreference.DEVICE_ROLE_RESPONDER,
                    config)
                    .build();

            cancel = session.start(preference);
        }

        void close() {
            active = false;
            try { if (cancel != null) cancel.cancel(); } catch (Throwable ignored) { }
            try { if (session != null) session.stop(); } catch (Throwable ignored) { }
            try { if (session != null) session.close(); } catch (Throwable ignored) { }
            session = null;
            cancel = null;
            ExecutorService e = executor;
            executor = null;
            if (e != null) e.shutdown();
        }

        @Override public void onOpened() {
            if (active) owner.noteState("open");
        }

        @Override public void onOpenFailed(int reason) {
            if (active) owner.noteFailure("open_failed_" + reason);
        }

        @Override public void onResults(RangingDevice peer, RangingData data) {
            if (active) owner.noteReading(reading(data));
        }

        @Override public void onStarted(RangingDevice peer, int technology) {
            if (active) owner.noteState("ranging");
        }

        @Override public void onStopped(RangingDevice peer, int technology) {
            if (active) owner.noteState("stopped");
        }

        @Override public void onClosed(int reason) {
            if (active) owner.noteState("closed");
        }

        /**
         * One reading as the house reads it. Never logged: distance and angle
         * are the session's data, and the peer stays the caller's address.
         */
        private static JSONObject reading(RangingData data) {
            JSONObject reading = new JSONObject();
            try {
                reading.put("at", System.currentTimeMillis());
                long sample = data.getTimestampMillis();
                if (sample > 0) reading.put("sample_at", sample);
                RangingMeasurement distance = data.getDistance();
                if (distance != null) {
                    reading.put("distance_m", JawnUwbSpec.round2(distance.getMeasurement()));
                    reading.put("distance_confidence",
                        JawnUwbSpec.confidenceName(distance.getConfidence()));
                }
                RangingMeasurement azimuth = data.getAzimuth();
                if (azimuth != null) {
                    reading.put("azimuth_deg", JawnUwbSpec.round2(azimuth.getMeasurement()));
                    reading.put("azimuth_confidence",
                        JawnUwbSpec.confidenceName(azimuth.getConfidence()));
                }
                RangingMeasurement elevation = data.getElevation();
                if (elevation != null) {
                    reading.put("elevation_deg", JawnUwbSpec.round2(elevation.getMeasurement()));
                    reading.put("elevation_confidence",
                        JawnUwbSpec.confidenceName(elevation.getConfidence()));
                }
                int technology = data.getRangingTechnology();
                reading.put("technology", technology == RangingManager.UWB ? "uwb" : technology);
                if (data.hasRssi()) reading.put("rssi", data.getRssi());
            } catch (Throwable ignored) {
                // a reading the platform could not fill in keeps its timestamp
            }
            return reading;
        }
    }
}
