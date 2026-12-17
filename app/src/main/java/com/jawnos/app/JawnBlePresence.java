package com.jawnos.app;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Room-level presence from the Bluetooth radios around the phone.
 *
 * The GPS service answers "where is this machine"; this answers "who is in the
 * room": a watch, a band, a tag or any filtered advertiser that the radio hears
 * is evidence the person (or their guest) is here, with no fix and no Play
 * services. The server's geofencing hints stay the wake path for places; this
 * is the always-on, building-level signal beside them.
 *
 * Battery: the scan is {@link ScanSettings#SCAN_MODE_LOW_POWER} by default (the
 * controller wakes for a short window roughly every five seconds), and the
 * software side reports an address at most once a minute even when the radio
 * sees it in every window. A caller that wants the faster
 * {@link ScanSettings#SCAN_MODE_BALANCED} duty cycle says {@code low_power:false}.
 * The callback is deduped by MAC with a sixty-second cooldown, and the retained
 * last-seen map is bounded, so neither the radio nor the preferences grow with a
 * busy room.
 *
 * The scan is independent of {@link JawnBleService}: that one holds GATT links
 * to watches and boards, this one only listens to advertisements.
 */
public final class JawnBlePresence {

    public static final String PREFS = "jawn_ble_presence";
    /** The refusal a bridge call gets when no filter can restrict the scan. */
    public static final String ERROR_FILTERS_REQUIRED = "filters_required";
    static final String KEY_FILTERS = "filters";
    static final String KEY_LAST_SEEN = "last_seen";
    static final String KEY_SCANNING = "scanning";
    static final String KEY_ERROR = "error";

    /** One report per address per minute, however often a window hears it. */
    private static final long COOLDOWN_MS = 60000;
    /** The last-seen map is a room's cast, not a census. */
    private static final int MAX_LAST_SEEN = 64;
    /** The cooldown map is pruned once it grows past this. */
    private static final int MAX_COOLDOWN_ENTRIES = 256;

    /** The scan that is actually running in this process, if any. A new
     *  process (or a service that was killed) has none, so a stale
     *  {@code scanning} preference is never reported as live. */
    private static volatile JawnBlePresence live;

    private final Context context;
    private final Object lock = new Object();
    private final Map<String, Long> lastNotified = new HashMap<>();

    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private volatile boolean scanning;

    public JawnBlePresence(Context context) {
        this.context = context.getApplicationContext();
    }

    // ---- the scan --------------------------------------------------------

    /**
     * Start the scan for the given filters. Returns false with a sentence (or
     * {@link #ERROR_FILTERS_REQUIRED}) in {@link #lastError(Context)} when the
     * phone cannot scan.
     *
     * At least one filter must name an address, a name or a service UUID. A
     * filter that names none of them matches every advertiser, and an
     * always-on scan of "everything in range" would report and persist every
     * radio around the person and cue the house for each one: a battery and
     * privacy footgun, so it is refused rather than run unbounded. Field-less
     * filters are dropped from the list, so a mixed request can never widen
     * the scan back to match-all.
     */
    public boolean start(JSONArray filters, boolean lowPower) {
        synchronized (lock) {
            stopLocked();
            String problem = precheck(context);
            if (problem != null) {
                fail(problem, problem);
                return false;
            }
            JSONArray normalized;
            try {
                normalized = normalizeFilters(filters);
            } catch (IllegalArgumentException e) {
                fail(e.getMessage(), e.getMessage());
                return false;
            }
            if (!hasUsableFilter(normalized)) {
                fail(ERROR_FILTERS_REQUIRED, "at least one filter is required");
                return false;
            }
            BluetoothLeScanner found = null;
            try {
                BluetoothManager manager =
                        (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                found = adapter == null ? null : adapter.getBluetoothLeScanner();
            } catch (Throwable t) {
                found = null;
            }
            if (found == null) {
                fail("Bluetooth LE scanning is not available right now.",
                        "Bluetooth LE scanning is not available right now.");
                return false;
            }
            ScanSettings.Builder settings = new ScanSettings.Builder()
                    .setScanMode(lowPower ? ScanSettings.SCAN_MODE_LOW_POWER
                            : ScanSettings.SCAN_MODE_BALANCED)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setReportDelay(0);
            ScanCallback cb = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    sighting(result);
                }

                @Override
                public void onBatchScanResults(List<ScanResult> results) {
                    if (results == null) return;
                    for (ScanResult result : results) sighting(result);
                }

                @Override
                public void onScanFailed(int errorCode) {
                    synchronized (lock) {
                        scanning = false;
                        scanner = null;
                        callback = null;
                        if (live == JawnBlePresence.this) live = null;
                    }
                    prefs().edit()
                            .putBoolean(KEY_SCANNING, false)
                            .putString(KEY_ERROR, "Bluetooth LE scan failed (" + errorCode + ").")
                            .apply();
                    JawnLog.append("ble presence: scan failed (" + errorCode + ")");
                }
            };
            try {
                found.startScan(buildScanFilters(normalized), settings.build(), cb);
            } catch (Throwable t) {
                fail("Bluetooth LE scan could not start: " + t.getMessage(),
                        "Bluetooth LE scan could not start: " + t.getMessage());
                return false;
            }
            scanner = found;
            callback = cb;
            scanning = true;
            live = this;
            prefs().edit()
                    .putBoolean(KEY_SCANNING, true)
                    .putString(KEY_FILTERS, normalized.toString())
                    .remove(KEY_ERROR)
                    .apply();
            JawnLog.append("ble presence: scan started (" + normalized.length()
                    + " filter(s), " + (lowPower ? "low power" : "balanced") + ")");
            return true;
        }
    }

    /** Stop the scan and tell the preferences; safe to call twice. */
    public void stop() {
        synchronized (lock) {
            stopLocked();
            prefs().edit().putBoolean(KEY_SCANNING, false).apply();
            JawnLog.append("ble presence: scan stopped");
        }
    }

    private void stopLocked() {
        if (scanner != null && callback != null) {
            try { scanner.stopScan(callback); } catch (Throwable ignored) { }
        }
        scanner = null;
        callback = null;
        scanning = false;
        if (live == this) live = null;
    }

    // ---- one sighting ----------------------------------------------------

    private void sighting(ScanResult result) {
        if (result == null) return;
        BluetoothDevice device;
        try { device = result.getDevice(); } catch (Throwable t) { return; }
        if (device == null) return;
        String address;
        try { address = device.getAddress(); } catch (Throwable t) { return; }
        if (address == null || address.isEmpty()) return;

        long now = System.currentTimeMillis();
        synchronized (lock) {
            Long previous = lastNotified.get(address);
            if (previous != null && now - previous < COOLDOWN_MS) return;
            lastNotified.put(address, now);
            if (lastNotified.size() > MAX_COOLDOWN_ENTRIES) pruneCooldown(now);
        }

        // The advertised name is in the scan record; asking the device for its
        // name would need BLUETOOTH_CONNECT and would wake a link. Never log
        // either the address or the name: they identify the person's kit.
        String name = "";
        try {
            ScanRecord record = result.getScanRecord();
            if (record != null) {
                String advertised = record.getDeviceName();
                if (advertised != null) name = advertised.trim();
            }
        } catch (Throwable ignored) { }
        int rssi = result.getRssi();

        synchronized (lock) {
            try {
                JSONObject row = new JSONObject();
                row.put("address", address);
                row.put("name", name);
                row.put("rssi", rssi);
                row.put("at", now);
                JSONArray kept = new JSONArray();
                kept.put(row);
                JSONArray seen = readLastSeen(context);
                for (int i = 0; i < seen.length() && kept.length() < MAX_LAST_SEEN; i++) {
                    JSONObject old = seen.optJSONObject(i);
                    if (old == null) continue;
                    if (address.equalsIgnoreCase(old.optString("address", ""))) continue;
                    kept.put(old);
                }
                prefs().edit()
                        .putString(KEY_LAST_SEEN, kept.toString())
                        .putBoolean(KEY_SCANNING, scanning)
                        .apply();
            } catch (Throwable t) {
                JawnLog.append("ble presence: could not record a sighting: " + t);
            }
        }

        // A fresh sighting is the house's cue to look (the geofence hint's
        // sibling). The cooldown above keeps this to once a minute per radio.
        JawnPhoneBridge.notifyHouse(context, "ble_presence");
    }

    private void pruneCooldown(long now) {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Long> entry : lastNotified.entrySet()) {
            if (now - entry.getValue() >= COOLDOWN_MS) stale.add(entry.getKey());
        }
        for (String address : stale) lastNotified.remove(address);
    }

    // ---- status ----------------------------------------------------------

    /** The live scan state plus what was last seen. */
    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            JawnBlePresence running = live;
            out.put("scanning", running != null && running.scanning);
            out.put("filters", readFilters(context));
            out.put("devices", readLastSeen(context));
            String error = prefs().getString(KEY_ERROR, "");
            if (error != null && !error.isEmpty()) out.put("error", error);
        } catch (Throwable ignored) { }
        return out;
    }

    public static JSONObject statusOf(Context context) {
        return new JawnBlePresence(context).status();
    }

    /** True only while a scan runs in this process. */
    public static boolean isScanning() {
        JawnBlePresence running = live;
        return running != null && running.scanning;
    }

    /** The sentence behind the last failed start, or "" when there is none. */
    public static String lastError(Context context) {
        String error = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ERROR, "");
        return error == null ? "" : error;
    }

    // ---- filters and preferences ----------------------------------------

    /** Validate and canonicalise what the bridge sent, throwing a sentence. */
    public static JSONArray normalizeFilters(JSONArray raw) {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        try {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject in = raw.optJSONObject(i);
                if (in == null) {
                    throw new IllegalArgumentException("Filter " + (i + 1) + " is not an object.");
                }
                JSONObject filter = new JSONObject();
                String address = in.optString("address", "").trim();
                if (!address.isEmpty()) {
                    address = address.toUpperCase(Locale.US);
                    if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                        throw new IllegalArgumentException(
                                "Filter " + (i + 1) + " has an address that is not a Bluetooth MAC.");
                    }
                    filter.put("address", address);
                }
                String name = in.optString("name", "");
                if (!name.isEmpty()) filter.put("name", name);
                String uuid = in.optString("service_uuid", "").trim();
                if (!uuid.isEmpty()) {
                    try {
                        filter.put("service_uuid", UUID.fromString(uuid).toString());
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException(
                                "Filter " + (i + 1) + " has a service_uuid that is not a UUID.");
                    }
                }
                // A filter with none of the three names everything. Drop it
                // here so the effective list is what the reply echoes and the
                // scan cannot be widened back to match-all by a stray object.
                if (filter.length() == 0) continue;
                out.put(filter);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalArgumentException(String.valueOf(t.getMessage()));
        }
        return out;
    }

    /** True when at least one normalized filter restricts the scan. */
    public static boolean hasUsableFilter(JSONArray filters) {
        if (filters == null) return false;
        for (int i = 0; i < filters.length(); i++) {
            JSONObject filter = filters.optJSONObject(i);
            if (filter == null) continue;
            if (!filter.optString("address", "").isEmpty()
                    || !filter.optString("name", "").isEmpty()
                    || !filter.optString("service_uuid", "").isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** The person-facing sentence behind a stored error code. */
    public static String describeError(String error) {
        if (ERROR_FILTERS_REQUIRED.equals(error)) {
            return "Presence scanning needs at least one filter: an address, a name or a service UUID.";
        }
        return error == null ? "" : error;
    }

    private static List<ScanFilter> buildScanFilters(JSONArray filters) {
        List<ScanFilter> out = new ArrayList<>();
        for (int i = 0; i < filters.length(); i++) {
            JSONObject filter = filters.optJSONObject(i);
            if (filter == null) continue;
            ScanFilter.Builder builder = new ScanFilter.Builder();
            String address = filter.optString("address", "");
            if (!address.isEmpty()) builder.setDeviceAddress(address);
            String name = filter.optString("name", "");
            if (!name.isEmpty()) builder.setDeviceName(name);
            String uuid = filter.optString("service_uuid", "");
            if (!uuid.isEmpty()) {
                try {
                    builder.setServiceUuid(ParcelUuid.fromString(uuid));
                } catch (Throwable ignored) { }
            }
            out.add(builder.build());
        }
        return out;
    }

    /** Persist the filters so a restarted service resumes the same scan. */
    public static void rememberFilters(Context context, JSONArray filters) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_FILTERS, filters == null ? "[]" : filters.toString())
                .apply();
    }

    public static JSONArray readFilters(Context context) {
        try {
            String json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_FILTERS, "");
            if (json != null && !json.isEmpty()) return new JSONArray(json);
        } catch (Throwable ignored) { }
        return new JSONArray();
    }

    public static JSONArray readLastSeen(Context context) {
        try {
            String json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_LAST_SEEN, "");
            if (json != null && !json.isEmpty()) return new JSONArray(json);
        } catch (Throwable ignored) { }
        return new JSONArray();
    }

    // ---- preflight -------------------------------------------------------

    /**
     * One sentence saying why this phone cannot scan right now, or null when it
     * can. Shared by the service and the bridge so both answer the same way.
     */
    public static String precheck(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null || !pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
                return "This phone has no Bluetooth LE radio, so presence scanning is unavailable.";
            }
        } catch (Throwable ignored) { }
        if (Build.VERSION.SDK_INT >= 31) {
            if (!granted(context, "android.permission.BLUETOOTH_SCAN")
                    || !granted(context, "android.permission.BLUETOOTH_CONNECT")) {
                return "Bluetooth scan and connect permissions are off; grant them in the JawnOS permissions screen.";
            }
        } else if (!granted(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            return "Location permission is off; Bluetooth LE scanning needs it on this Android version. Grant it in the JawnOS permissions screen.";
        }
        BluetoothAdapter adapter = null;
        try {
            BluetoothManager manager =
                    (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = manager == null ? null : manager.getAdapter();
        } catch (Throwable ignored) { }
        if (adapter == null) {
            return "Bluetooth is not available on this phone.";
        }
        boolean enabled;
        try {
            enabled = adapter.isEnabled();
        } catch (SecurityException e) {
            return "Bluetooth permission is off; grant it in the JawnOS permissions screen.";
        } catch (Throwable t) {
            return "Bluetooth is not available right now.";
        }
        if (!enabled) {
            return "Bluetooth is turned off; presence scanning needs it on.";
        }
        try {
            if (adapter.getBluetoothLeScanner() == null) {
                return "Bluetooth LE scanning is not available right now.";
            }
        } catch (Throwable t) {
            return "Bluetooth LE scanning is not available right now.";
        }
        return null;
    }

    private static boolean granted(Context context, String permission) {
        try {
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- internals -------------------------------------------------------

    /** Store the error code (what the bridge reports) and log the sentence. */
    private void fail(String error, String sentence) {
        prefs().edit()
                .putBoolean(KEY_SCANNING, false)
                .putString(KEY_ERROR, error == null ? "" : error)
                .apply();
        if (sentence != null && !sentence.isEmpty()) {
            JawnLog.append("ble presence: " + sentence);
        }
    }

    /** Let a caller (the service's static start) record its own refusal. */
    public static void rememberError(Context context, String error) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ERROR, error == null ? "" : error)
                .apply();
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
