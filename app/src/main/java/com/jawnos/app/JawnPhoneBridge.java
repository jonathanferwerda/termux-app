package com.jawnos.app;

import android.content.Context;
import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.pm.PackageManager;
import android.os.Build;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * window.JawnPhone: the house's phone facts, handed to the native side because a
 * call arrives when no page is open. One blob rides it, kept fresh by the page
 * (public/js/manager/manager.js, jawnPhoneSync):
 *
 *   blocked - the desk's blacklist, as bare digits. JawnCallScreeningService
 *             refuses a listed caller before the phone rings.
 *   names   - the house's numbers by name. The in-call screen names the caller,
 *             and the app's contacts can wear the house's own names.
 *   avatars - a small round picture per number, as a data URI, for the in-call
 *             screen; the app's own logo stands in for anyone without one.
 *
 * The blob is kept in SharedPreferences rather than a static: call screening is
 * often started into a process with no WebView up, so the list has to be there
 * when the phone rings, not only while a page is loaded. Numbers are compared on
 * their last ten digits, the way the house matches them (subs::phone_number_app).
 */
public class JawnPhoneBridge {

    private static final String PREFS = "jawn_phone";
    private static final String FACTS = "facts";
    private static final String CALLS = "blocked_calls";
    private static final String CALLS_LOG = "calls";
    /** Serializes the calls queue between recordCall, takeCalls and requeue. */
    private static final Object CALLS_LOCK = new Object();

    /** The gateway adapter's name when the house did not name one. */
    private static final String DEFAULT_GATEWAY_BLUETOOTH = "jawn-gateway";

    private final Context context;

    public JawnPhoneBridge(Context context) {
        this.context = context.getApplicationContext();
    }

    // ---- the page's side ----

    @JavascriptInterface
    public void setFacts(String json) {
        try {
            prefs().edit().putString(FACTS, json == null ? "" : json).apply();
            JSONObject facts = (json == null || json.isEmpty())
                    ? new JSONObject() : new JSONObject(json);
            boolean quiet = facts.optBoolean("silence", false);
            if (!quiet) {
                JSONObject ivr = facts.optJSONObject("ivr");
                quiet = ivr != null && ivr.optBoolean("silence", false);
            }
            // Facts may turn silence on, never off: a stale sync response can
            // arrive after the manager's explicit setSilence('0') and must not
            // make the phone audible again. The page's silence poll is the off
            // switch.
            if (quiet) JawnSilence.set(context, true);
        } catch (Throwable ignored) { }
    }

    /** The manager's silence push, with no wait for the periodic sync. */
    @JavascriptInterface
    public void setSilence(String on) {
        String value = on == null ? "" : on.trim().toLowerCase(java.util.Locale.US);
        JawnSilence.set(context,
                "1".equals(value) || "true".equals(value)
                        || "yes".equals(value) || "on".equals(value));
    }

    @JavascriptInterface
    public boolean silence() {
        return JawnSilence.active(context);
    }

    @JavascriptInterface
    public String facts() {
        try { return prefs().getString(FACTS, ""); } catch (Throwable t) { return ""; }
    }

    /** Open the default dialer with the number typed in; this places no call. */
    @JavascriptInterface
    public void dial(String number) {
        try {
            if (number == null) return;
            String clean = number.replaceAll("[^0-9+*#]", "");
            if (clean.isEmpty()) return;
            Intent intent = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + clean));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable ignored) { }
    }

    /**
     * Is this app the phone app? Without the dialer role Android hands incoming
     * calls to another dialer, and the in-call service (which answers for the
     * reception) never runs at all.
     */
    @JavascriptInterface
    public String dialerRole() {
        try {
            android.app.role.RoleManager rm =
                (android.app.role.RoleManager) context.getSystemService(Context.ROLE_SERVICE);
            if (rm == null || !rm.isRoleAvailable(android.app.role.RoleManager.ROLE_DIALER)) return "no";
            return rm.isRoleHeld(android.app.role.RoleManager.ROLE_DIALER) ? "yes" : "no";
        } catch (Throwable t) { return "no"; }
    }

    /** Ask to become the phone app. The system shows its own confirmation. */
    @JavascriptInterface
    public void requestDialer() {
        try {
            android.app.role.RoleManager rm =
                (android.app.role.RoleManager) context.getSystemService(Context.ROLE_SERVICE);
            if (rm == null) return;
            Intent intent = rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_DIALER);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable ignored) { }
    }

    /** The calls this phone refused, handed over and cleared in one step. */
    @JavascriptInterface
    public String takeBlockedCalls() {
        try {
            String calls = prefs().getString(CALLS, "[]");
            prefs().edit().putString(CALLS, "[]").apply();
            return calls == null ? "[]" : calls;
        } catch (Throwable t) { return "[]"; }
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SharedPreferences prefsOf(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- the native half's side (no page needed) ----

    /** Is this caller on the desk's blacklist? Compared on the last ten digits. */
    public static boolean isBlocked(Context context, String number) {
        String want = lastTen(number);
        if (want.isEmpty()) return false;
        try {
            JSONArray list = factsOf(context).optJSONArray("blocked");
            if (list == null) return false;
            for (int i = 0; i < list.length(); i++) {
                if (lastTen(list.optString(i)).equals(want)) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** The house's name for this number, or "" when it does not know it. */
    public static String nameFor(Context context, String number) {
        return valueFor(context, "names", number);
    }

    // ---- the IVR policy (fed by GET /manager/phone/sync) ----

    /** Is the reception flow enabled for this phone? */
    public static boolean ivrEnabled(Context context) {
        // A silent house keeps the reception on: every call has to go there.
        if (JawnSilence.active(context)) return true;
        return "yes".equals(ivrFacts(context).optString("enabled", "no"));
    }

    /** unknown, all or off: which callers the reception flow should take. */
    public static String ivrRoute(Context context) {
        return ivrFacts(context).optString("route", "unknown");
    }

    /** The selected gateway's signatorial (or IP), or "" when none is set. */
    public static String ivrMachine(Context context) {
        return ivrFacts(context).optString("machine", "");
    }

    /** The Bluetooth name of the gateway adapter (e.g. jawn-gateway). */
    public static String ivrBluetoothName(Context context) {
        String name = ivrFacts(context).optString("bluetooth", "");
        return name == null || name.trim().isEmpty() ? DEFAULT_GATEWAY_BLUETOOTH : name.trim();
    }

    /** Is the selected gateway's remote_machines row connected right now? */
    public static boolean ivrMachineAvailable(Context context) {
        return ivrFacts(context).optBoolean("machine_available", false);
    }

    /**
     * The house's relationship for this number: self, friend, stranger, enemy,
     * or "" when the house has no person for it. Fed by GET /manager/phone/sync.
     */
    public static String relationshipFor(Context context, String number) {
        String want = lastTen(number);
        if (want.isEmpty()) return "";
        try {
            JSONObject map = factsOf(context).optJSONObject("relationships");
            if (map == null) return "";
            Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (!lastTen(k).equals(want)) continue;
                JSONObject row = map.optJSONObject(k);
                String value = row == null ? "" : row.optString("value", "");
                return value == null ? "" : value;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    /** The per-number route set from the Phone app, or "" when the person decides. */
    public static String routeFor(Context context, String number) {
        return valueFor(context, "routes", number);
    }

    /**
     * Which flow an incoming number gets: ring, ivr, voicemail or reject.
     * The order is the house's: an explicit route for the number wins, then the
     * caller's relationship, then - for a number the house cannot name -
     * "unknown". With the reception flow off, everything rings.
     */
    public static String ivrFlowFor(Context context, String number) {
        // Silence is the king of the phone: whoever is calling, the call is
        // answered by the receptionist, not rung through.
        if (JawnSilence.active(context)) return "ivr";
        if (!ivrEnabled(context)) return "ring";
        if (isBlocked(context, number)) return flowNamed(context, "blacklisted");
        String route = routeFor(context, number);
        if (!route.isEmpty()) return route;
        String bucket = relationshipFor(context, number);
        if (bucket.isEmpty()) {
            bucket = nameFor(context, number).isEmpty() ? "unknown" : "stranger";
        }
        String flow = flowNamed(context, bucket);
        return flow.isEmpty() ? "ring" : flow;
    }

    /**
     * Should this call be answered and handed to the Bluetooth gateway?
     *
     * The gateway is reachable when one is named and online, or - the fact that
     * matters most, because it is what carries the audio - when a Bluetooth
     * Hands-Free device is connected right now. The settings key is a hint that
     * can be stale in the page-written facts; the connected headset is not.
     */
    public static boolean ivrShouldScreen(Context context, String number) {
        if (!ivrEnabled(context)) return false;
        boolean hasList = ivrHasMachines(context);
        boolean any = false;
        for (Gateway gateway : ivrGateways(context)) {
            if (gateway.enabled) { any = true; break; }
        }
        // An explicit empty list means no gateway, not "fall back to the old
        // single machine"; an absent list keeps the older single-gateway test.
        if (hasList) {
            if (!any) return false;
        }
        else if (!ivrMachineAvailable(context) && !JawnIvrAudio.scoAvailable(context)) {
            return false;
        }
        return ivrScreened(ivrFlowFor(context, number));
    }

    /**
     * Is this flow one the phone answers for the gateway? Anything the house
     * named is: the older "ivr" and "voicemail" words, and a flow of its own.
     * "ring" and "reject" are decisions the phone keeps to itself.
     */
    public static boolean ivrScreened(String flow) {
        return flow != null && !flow.isEmpty()
                && !"ring".equals(flow) && !"reject".equals(flow);
    }

    private static String flowNamed(Context context, String bucket) {
        try {
            JSONObject flows = ivrFacts(context).optJSONObject("flows");
            if (flows == null || bucket == null || bucket.isEmpty()) return "";
            String flow = flows.optString(bucket, "");
            return flow == null ? "" : flow;
        } catch (Throwable t) { return ""; }
    }

    /**
     * Is the house holding the caller on music after the thanks? The gateway
     * plays it and keeps the line up, so the in-call watchdog must not hang up
     * at the end of the prompts. The choice is the IVR pane's Hold music.
     */
    public static boolean ivrHoldOn(Context context) {
        String hold = ivrFacts(context).optString("hold", "");
        return hold != null && !hold.isEmpty() && !"none".equalsIgnoreCase(hold);
    }

    private static JSONObject ivrFacts(Context context) {
        try {
            JSONObject ivr = factsOf(context).optJSONObject("ivr");
            return ivr == null ? new JSONObject() : ivr;
        } catch (Throwable t) { return new JSONObject(); }
    }

    /** One ranked gateway the house handed the phone. */
    public static final class Gateway {
        public final String key, signatorial, bluetooth, hostname, audio;
        public final boolean enabled, available, able, local;
        public final int rank;
        Gateway(String key, String signatorial, String bluetooth, String hostname, String audio,
                boolean enabled, boolean available, boolean able, boolean local, int rank) {
            this.key = key == null ? "" : key;
            this.signatorial = signatorial == null ? "" : signatorial;
            this.bluetooth = bluetooth == null ? "" : bluetooth;
            this.hostname = hostname == null ? "" : hostname;
            this.audio = audio == null ? "" : audio;
            this.enabled = enabled;
            this.available = available;
            this.able = able;
            this.local = local;
            this.rank = rank;
        }
    }

    /** Did the house hand over the ranked list, even an empty one? */
    public static boolean ivrHasMachines(Context context) {
        try { return ivrFacts(context).optJSONArray("machines") != null; }
        catch (Throwable t) { return false; }
    }

    /** The ranked gateways, in the order the house saved them. */
    public static List<Gateway> ivrGateways(Context context) {
        List<Gateway> out = new ArrayList<>();
        try {
            JSONArray arr = ivrFacts(context).optJSONArray("machines");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject row = arr.optJSONObject(i);
                if (row == null) continue;
                String key = row.optString("key", "");
                if (key == null || key.trim().isEmpty()) continue;
                String sig = row.optString("signatorial", key);
                out.add(new Gateway(
                        key.trim(),
                        sig == null || sig.trim().isEmpty() ? key.trim() : sig.trim(),
                        text(row.optString("bluetooth", "")),
                        row.optString("hostname", key),
                        row.optString("audio", ""),
                        row.optBoolean("enabled", true),
                        row.optBoolean("available", false),
                        row.optBoolean("able", false),
                        row.optBoolean("local", false),
                        row.optInt("rank", i + 1)));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /**
     * The gateways a call may be screened on, in the house's order.
     *
     * An absent list is the older single machine (the scalar ivr_machine /
     * ivr_bluetooth rows). That one is kept trust-first: it is not required to
     * advertise the ability, because it predates the advert, and it may name no
     * machine at all - "" then asks the house's own default gateway, which is
     * exactly what the old single-machine code did. An explicit list is used as
     * saved, including an empty one.
     */
    public static List<Gateway> ivrCandidates(Context context) {
        if (ivrHasMachines(context)) return ivrGateways(context);
        List<Gateway> out = new ArrayList<>();
        String machine = ivrMachine(context);
        String bluetooth = ivrBluetoothName(context);
        if (bluetooth.isEmpty() && machine.isEmpty()) return out;
        out.add(new Gateway(
                machine,
                machine.isEmpty() ? "this house's gateway" : machine,
                bluetooth,
                machine,
                "",
                true,
                true,
                true,
                false,
                1));
        return out;
    }

    /** How long the pre-answer beacon scan may take. */
    private static final long BEACON_SCAN_MS = 1200;

    /**
     * The candidates, ranked by the RSSI of their gateway beacon.
     *
     * The house's order is the fallback. When the phone can see the gateways'
     * "jawnos-&lt;machine&gt;" advertisements, the strongest is tried first; a
     * candidate not seen keeps its place after the seen ones. This is the
     * advertisement RSSI, not the connected link's: the connection's channel
     * and power control read ~20 dB differently on the same watch.
     */
    public static List<Gateway> ivrCandidatesByBeacon(Context context) {
        List<Gateway> candidates = ivrCandidates(context);
        if (!ivrHasMachines(context) || candidates.size() < 2) return candidates;
        Map<String, Integer> rssi = beaconRssi(context, candidates);
        return orderByRssi(candidates, rssi);
    }

    /** One short scan for the candidates' adapter names; empty on any failure. */
    private static Map<String, Integer> beaconRssi(Context context, List<Gateway> candidates) {
        Map<String, Integer> best = new HashMap<>();
        Set<String> names = new HashSet<>();
        for (Gateway gateway : candidates) {
            String name = gateway.bluetooth == null ? "" : gateway.bluetooth.trim().toLowerCase(Locale.US);
            if (!name.isEmpty()) names.add(name);
        }
        if (names.isEmpty()) return best;
        try {
            if (Build.VERSION.SDK_INT >= 31
                    && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                        != PackageManager.PERMISSION_GRANTED) {
                return best;
            }
            if (Build.VERSION.SDK_INT < 31
                    && context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
                return best;
            }
            BluetoothManager bm = (BluetoothManager) context.getApplicationContext()
                    .getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null || !adapter.isEnabled()) return best;
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return best;
            final CountDownLatch done = new CountDownLatch(1);
            ScanCallback callback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    if (result == null) return;
                    String name = null;
                    ScanRecord record = result.getScanRecord();
                    if (record != null) name = record.getDeviceName();
                    if (name == null) {
                        BluetoothDevice device = result.getDevice();
                        if (device != null) {
                            try { name = device.getName(); } catch (Throwable ignored) { }
                        }
                    }
                    if (name == null) return;
                    String key = name.trim().toLowerCase(Locale.US);
                    if (!names.contains(key)) return;
                    Integer old = best.get(key);
                    if (old == null || result.getRssi() > old) best.put(key, result.getRssi());
                }
                @Override public void onScanFailed(int errorCode) { done.countDown(); }
            };
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            try {
                scanner.startScan(null, settings, callback);
            } catch (Throwable t) {
                return best;
            }
            try {
                done.await(BEACON_SCAN_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try { scanner.stopScan(callback); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return best;
    }

    /**
     * Order the candidates by their beacon RSSI: the seen, strongest first,
     * then the unseen in the house's order. Pure, so it is unit-testable.
     */
    public static List<Gateway> orderByRssi(List<Gateway> candidates, Map<String, Integer> rssi) {
        List<Gateway> out = new ArrayList<>();
        if (candidates == null) return out;
        if (rssi == null || rssi.isEmpty()) {
            out.addAll(candidates);
            return out;
        }
        List<Gateway> seen = new ArrayList<>();
        List<Gateway> unseen = new ArrayList<>();
        for (Gateway gateway : candidates) {
            String key = gateway.bluetooth == null ? "" : gateway.bluetooth.trim().toLowerCase(Locale.US);
            if (rssi.containsKey(key)) seen.add(gateway); else unseen.add(gateway);
        }
        Collections.sort(seen, (a, b) -> {
            String ak = a.bluetooth == null ? "" : a.bluetooth.trim().toLowerCase(Locale.US);
            String bk = b.bluetooth == null ? "" : b.bluetooth.trim().toLowerCase(Locale.US);
            return Integer.compare(rssi.get(bk), rssi.get(ak));
        });
        out.addAll(seen);
        out.addAll(unseen);
        return out;
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }

    /** The caller's picture as a data URI, or "" when the house has none. */
    public static String avatarFor(Context context, String number) {
        return valueFor(context, "avatars", number);
    }

    private static String valueFor(Context context, String key, String number) {
        String want = lastTen(number);
        if (want.isEmpty()) return "";
        try {
            JSONObject map = factsOf(context).optJSONObject(key);
            if (map == null) return "";
            Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (lastTen(k).equals(want)) {
                    String value = map.optString(k, "");
                    return value == null ? "" : value;
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    /**
     * The finished calls, handed over and cleared in one step: one record per
     * call, written by JawnInCallService when the call ends - whether or not a
     * page was up, which is the whole point of keeping them here.
     */
    @JavascriptInterface
    public String takeCalls() {
        try {
            synchronized (CALLS_LOCK) {
                SharedPreferences p = prefs();
                String calls = p.getString(CALLS_LOG, "[]");
                p.edit().putString(CALLS_LOG, "[]").apply();
                return calls == null || calls.isEmpty() ? "[]" : calls;
            }
        } catch (Throwable t) { return "[]"; }
    }

    /** Remember a finished call, for the page to file when it is next up. */
    public static void recordCall(Context context, String number, String direction,
                                  long started, long ended, boolean answered) {
        recordCall(context, number, direction, started, ended, answered, false);
    }

    /** The same record, saying whether the reception flow answered it. */
    public static void recordCall(Context context, String number, String direction,
                                  long started, long ended, boolean answered, boolean screened) {
        recordCall(context, number, direction, started, ended, answered, screened, "");
    }

    public static void recordCall(Context context, String number, String direction,
                                  long started, long ended, boolean answered, boolean screened,
                                  String gateway) {
        String want = lastTen(number);
        if (want.isEmpty() || context == null) return;
        final Context app = context.getApplicationContext();
        final String dir = direction == null ? "incoming" : direction;
        final String gw = gateway == null ? "" : gateway.trim();
        final JSONObject call = new JSONObject();
        try {
            call.put("number", want);
            call.put("direction", dir);
            call.put("started", started);
            call.put("ended", ended);
            call.put("answered", answered);
            if (screened) call.put("screened", true);
            if (!gw.isEmpty()) call.put("gateway", gw);
        } catch (Throwable t) {
            JawnLog.append("call: could not build the record: " + t);
            return;
        }
        try {
            SharedPreferences p = prefsOf(app);
            synchronized (CALLS_LOCK) {
                String raw = p.getString(CALLS_LOG, "[]");
                JSONArray list = new JSONArray(raw == null || raw.isEmpty() ? "[]" : raw);
                list.put(call);
                p.edit().putString(CALLS_LOG, list.toString()).apply();
                // Detach this record before the native post so the page's
                // takeCalls() fallback cannot also file the same call.
                list.remove(list.length() - 1);
                p.edit().putString(CALLS_LOG, list.toString()).apply();
            }
        } catch (Throwable t) {
            JawnLog.append("call: could not queue the record: " + t);
        }
        postCallRecord(app, want, dir, started, ended, answered, gw, call);
    }

    /**
     * File a finished call natively via POST /manager/phone/call. If the house
     * does not accept it, put the record back on CALLS_LOG for the Phone page's
     * takeCalls() fallback.
     */
    private static void postCallRecord(final Context app, final String number,
                                       final String direction, final long started,
                                       final long ended, final boolean answered,
                                       final String gateway, final JSONObject record) {
        new Thread(new Runnable() {
            @Override public void run() {
                int port = JawnLauncher.getJawnPort(app);
                String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
                HttpURLConnection conn = null;
                boolean ok = false;
                try {
                    String body = "event=log&timestamp=" + ended
                            + "&number=" + Uri.encode(number == null ? "" : number)
                            + "&direction=" + Uri.encode(direction == null ? "incoming" : direction)
                            + "&started=" + started
                            + "&ended=" + ended
                            + "&answered=" + (answered ? "yes" : "no")
                            + "&gateway=" + Uri.encode(gateway == null ? "" : gateway);
                    byte[] bytes = body.getBytes("UTF-8");
                    conn = (HttpURLConnection) new URL(origin + "/manager/phone/call").openConnection();
                    trustHouse(conn, app);
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(6000);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    conn.setFixedLengthStreamingMode(bytes.length);
                    String cookie = presidentCookie(app, origin, port);
                    if (cookie != null && !cookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                    OutputStream out = conn.getOutputStream();
                    try { out.write(bytes); } finally { out.close(); }
                    int code = conn.getResponseCode();
                    if (code != 200) {
                        JawnLog.append("call: file answered " + code);
                    } else {
                        String reply = readQuietly(conn.getInputStream());
                        boolean refused = true;
                        if (reply != null) {
                            try {
                                JSONObject json = new JSONObject(reply);
                                if (json.optInt("ok", 0) != 0) refused = false;
                            } catch (Throwable ignored) { }
                        }
                        if (refused) {
                            JawnLog.append("call: house refused the record: " + reply);
                        } else {
                            ok = true;
                        }
                    }
                } catch (Throwable t) {
                    JawnLog.append("call: could not file the finished call: " + t);
                } finally {
                    if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
                }
                if (!ok) requeueCall(app, record);
            }
        }, "jawn-call-log").start();
    }

    private static void requeueCall(Context context, JSONObject call) {
        if (context == null || call == null) return;
        try {
            SharedPreferences p = prefsOf(context);
            synchronized (CALLS_LOCK) {
                String raw = p.getString(CALLS_LOG, "[]");
                JSONArray list = new JSONArray(raw == null || raw.isEmpty() ? "[]" : raw);
                list.put(call);
                p.edit().putString(CALLS_LOG, list.toString()).apply();
            }
        } catch (Throwable t) {
            JawnLog.append("call: could not requeue the record: " + t);
        }
    }

    /** Remember a refused call, so the page can file it once it is open again. */
    public static void recordBlockedCall(Context context, String number) {
        String want = lastTen(number);
        if (want.isEmpty()) return;
        try {
            SharedPreferences p = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = p.getString(CALLS, "[]");
            JSONArray list = new JSONArray(raw == null || raw.isEmpty() ? "[]" : raw);
            JSONObject call = new JSONObject();
            call.put("number", want);
            call.put("at", System.currentTimeMillis());
            list.put(call);
            p.edit().putString(CALLS, list.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /** The comparable part of a number: its digits, and at most the last ten. */
    public static String lastTen(String number) {
        if (number == null) return "";
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (Character.isDigit(c)) digits.append(c);
        }
        String d = digits.toString();
        return d.length() > 10 ? d.substring(d.length() - 10) : d;
    }

    // ---- telling the gateway a screened call is over ----

    /**
     * Tell the house's gateway the call it was carrying has ended. The
     * gateway hangs up on its own timeout too, so this is a courtesy: it frees
     * the handed-over link and keeps a late prompt out of the next call. It
     * runs off the main thread - the call has already gone by the time it
     * starts - and a failure changes nothing.
     */
    public static void cancelGateway(final Context context) {
        cancelGateway(context, "");
    }

    public static void cancelGateway(final Context context, final String machine) {
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                int port = JawnLauncher.getJawnPort(app);
                String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(origin + "/manager/sco/cancel").openConnection();
                    trustHouse(conn, app);
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(4000);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    String gateway = text(machine);
                    byte[] bytes = gateway.isEmpty()
                            ? new byte[0]
                            : ("machine=" + Uri.encode(gateway)).getBytes("UTF-8");
                    if (bytes.length > 0) {
                        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                        conn.setFixedLengthStreamingMode(bytes.length);
                    }
                    String cookie = presidentCookie(app, origin, port);
                    if (cookie != null && !cookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                    OutputStream out = conn.getOutputStream();
                    try { out.write(bytes); } finally { out.close(); }
                    JawnLog.append("ivr: gateway cancel " + conn.getResponseCode());
                } catch (Throwable t) {
                    JawnLog.append("ivr: gateway cancel failed: " + t);
                } finally {
                    if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
                }
            }
        }, "jawn-ivr-cancel").start();
    }

    /**
     * POST /manager/sco/rtc: start or stop the WebRTC bridge on the machine that
     * is carrying the call. This is the same hop the Manager's screening panel
     * makes (public/js/manager/screening.js, jawnScreenRtcSignal), reused so the
     * in-call screen can offer the bridge without a page.
     *
     * The gateway spawns its bridge on "start" and closes it on "stop"; the media
     * itself is carried by whichever window can hold a microphone, because this
     * app has no WebRTC peer of its own.
     *
     * Returns the gateway's reply as text ({"ok":1,"state":"starting"} or
     * {"ok":0,"error":"..."}), or null when the house did not answer. Blocks for
     * up to the read timeout, so it belongs on a worker thread.
     */
    public static String scoRtc(Context context, String action) {
        return scoRtc(context, action, "");
    }

    public static String scoRtc(Context context, String action, String machine) {
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            String gateway = text(machine);
            String body = "action=" + Uri.encode(action == null ? "" : action);
            if (!gateway.isEmpty()) body += "&machine=" + Uri.encode(gateway);
            byte[] bytes = body.getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(origin + "/manager/sco/rtc").openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(bytes.length);
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            OutputStream out = conn.getOutputStream();
            try { out.write(bytes); } finally { out.close(); }
            if (conn.getResponseCode() != 200) {
                JawnLog.append("rtc: start/stop answered " + conn.getResponseCode());
                return null;
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) buffer.write(buf, 0, n);
                return buffer.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            JawnLog.append("rtc: bridge request failed: " + t);
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * POST /manager/sco/hold: the hold music the gateway plays into a call it
     * is carrying.
     *
     * The contract with the house: a form-urlencoded POST whose one field is
     * `action`, with the value `start` or `stop` - the same {action:'start'} /
     * {action:'stop'} body /manager/sco/rtc takes. The reply is JSON: {"ok":1}
     * when the gateway has started or stopped the music, or
     * {"ok":0,"error":"..."} naming why it did not (no music configured, or no
     * call on the gateway). Any status other than 200, or a body that cannot be
     * read as JSON, means the house did not answer and the screen's hold state
     * is left where it was.
     *
     * Blocks for up to the read timeout, so it belongs on a worker thread.
     */
    public static String scoHold(Context context, String action) {
        return scoHold(context, action, "");
    }

    public static String scoHold(Context context, String action, String machine) {
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            String gateway = text(machine);
            String body = "action=" + Uri.encode(action == null ? "" : action);
            if (!gateway.isEmpty()) body += "&machine=" + Uri.encode(gateway);
            byte[] bytes = body.getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(origin + "/manager/sco/hold").openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(bytes.length);
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            OutputStream out = conn.getOutputStream();
            try { out.write(bytes); } finally { out.close(); }
            if (conn.getResponseCode() != 200) {
                JawnLog.append("hold: start/stop answered " + conn.getResponseCode());
                return null;
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) buffer.write(buf, 0, n);
                return buffer.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            JawnLog.append("hold: request failed: " + t);
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * A delivered text or picture is in the store: ask the house to file it
     * now. The manager's check route reads the store and pushes the row to
     * Chat; the utility timer stays only as the fallback when this request
     * cannot land.
     *
     * {@code ble_presence} is the same kind of cue for a Bluetooth sighting
     * (JawnBlePresence, JawnCompanionService): a wake for the manager, never a
     * fact it has to trust - the app's {@code ble.presence_status} verb is the
     * record. The Perl tree has no ingest route for it yet; a missing route
     * answers 404, which only this app's log notes, so the cue still wakes the
     * manager once the route is added.
     */
    public static void notifyHouse(Context context, String kind) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        // "uwb" is a presence ping, not a message: it must not fall through to
        // the sms check. The manager route is the house side's to add; until it
        // exists the request 404s and the ranging session carries on.
        final String route = "mms".equals(kind) ? "mms_list_check"
                : "notification".equals(kind) ? "notification_check"

                : "ble_presence".equals(kind) ? "ble_presence_check"
                // Activity transitions get their own check; the Perl
                // /manager/configure/activity_check route is a follow-up, so an
                // older house answers 404 (logged, harmless).
                : "activity".equals(kind) ? "activity_check"
                : "uwb".equals(kind) ? "uwb_check" : "sms_list_check";

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                int port = JawnLauncher.getJawnPort(app);
                String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
                conn = (HttpURLConnection) new URL(origin + "/manager/configure/" + route).openConnection();
                trustHouse(conn, app);
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(8000);
                conn.setRequestMethod("GET");
                String cookie = presidentCookie(app, origin, port);
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
                int code = conn.getResponseCode();
                if (code != 200) {
                    JawnLog.append("message check (" + route + ") answered " + code);
                }
            } catch (Throwable t) {
                JawnLog.append("message check (" + route + ") failed: " + t);
            } finally {
                if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
            }
        }, "jawn-message-check").start();
    }

    /**
     * POST an appointment write to /manager/appointment/writer with the house's
     * session cookie. Blocks for up to the read timeout, so call it from a
     * worker thread. Returns true when the house accepted the write.
     */
    public static boolean postAppointment(Context context, JSONObject fields) {
        if (context == null || fields == null) return false;
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            byte[] bytes = encodeForm(fields).getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(origin + "/manager/appointment/writer").openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(bytes.length);
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            OutputStream out = conn.getOutputStream();
            try { out.write(bytes); } finally { out.close(); }
            int code = conn.getResponseCode();
            if (code != 200) {
                JawnLog.append("appointment: writer answered " + code);
                return false;
            }
            String reply = readQuietly(conn.getInputStream());
            if (reply == null) {
                JawnLog.append("appointment: writer returned no answer");
                return false;
            }
            try {
                JSONObject json = new JSONObject(reply);
                if (json.has("ok") && json.optInt("ok", 1) == 0) {
                    JawnLog.append("appointment: writer refused: "
                            + json.optString("error", reply));
                    return false;
                }
            } catch (Throwable t) {
                // A gated HTML page (or any non-JSON answer) is a refusal, not
                // an accepted write: do not report success for it.
                JawnLog.append("appointment: writer answered non-JSON");
                return false;
            }
            return true;
        } catch (Throwable t) {
            JawnLog.append("appointment: writer failed: " + t);
            return false;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /** URL-encode a flat JSON object as an application/x-www-form-urlencoded body. */
    private static String encodeForm(JSONObject fields) {
        StringBuilder body = new StringBuilder();
        Iterator<String> keys = fields.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || key.isEmpty()) continue;
            Object value = fields.opt(key);
            String text = value == null || value == JSONObject.NULL
                    ? "" : String.valueOf(value);
            if (body.length() > 0) body.append('&');
            body.append(Uri.encode(key)).append('=').append(Uri.encode(text));
        }
        return body.toString();
    }

    /**
     * window.JawnPhone.appointment(json): accept a flat appointment write from
     * the page and post it from a worker thread.
     */
    @JavascriptInterface
    public String appointment(String json) {
        if (json == null || json.trim().isEmpty()) return "empty";
        final JSONObject fields;
        try {
            fields = new JSONObject(json);
        } catch (Throwable t) {
            return "bad json";
        }
        if (fields.length() == 0) return "empty";
        final Context app = context.getApplicationContext();
        try {
            new Thread(new Runnable() {
                @Override public void run() { postAppointment(app, fields); }
            }, "jawn-appointment").start();
        } catch (Throwable t) {
            JawnLog.append("appointment: worker failed: " + t);
            return "error";
        }
        return "ok";
    }

    /**
     * POST /manager/sco/voicemail: the house's voicemail, now - the flow's
     * greeting (or words the person typed) plays and the message is recorded,
     * instead of after the rest of the flow.
     *
     * The one field is `text`, optional words to speak before the recording.
     * This screen has no typed line, so it posts none and the house's own
     * greeting plays. A 200 reply is {"ok":1,"flow":"...","step":"voicemail"} or
     * {"ok":0,"error":"..."} - no call is up, or it is already recording. A
     * refusal can also arrive on an error status, so the body is read either
     * way and handed back verbatim; failure says only what the request itself
     * did (timeout, status, connection). The call is deliberately left alone:
     * the gateway ends it when the recording does, so nothing here hangs up.
     * Blocks for up to the read timeout, so it belongs on a worker thread.
     */
    public static ScoReply scoVoicemail(Context context, String text) {
        return scoVoicemail(context, text, "");
    }

    public static ScoReply scoVoicemail(Context context, String text, String machine) {
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            String gateway = text(machine);
            String body = "text=" + Uri.encode(text == null ? "" : text);
            if (!gateway.isEmpty()) body += "&machine=" + Uri.encode(gateway);
            byte[] bytes = body.getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(origin + "/manager/sco/voicemail").openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(bytes.length);
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            OutputStream out = conn.getOutputStream();
            try { out.write(bytes); } finally { out.close(); }
            int code = conn.getResponseCode();
            if (code != 200) {
                // a refusal can ride an error status; read it before saying
                // only the number, so the gateway's own words still surface
                JawnLog.append("voicemail: request answered " + code);
                return new ScoReply(readQuietly(conn.getErrorStream()), "the house answered " + code);
            }
            return new ScoReply(readQuietly(conn.getInputStream()), null);
        } catch (Throwable t) {
            JawnLog.append("voicemail: request failed: " + t);
            return new ScoReply(null, requestFailure(t));
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * One house reply, or why there was none.
     *
     * body is the raw text whenever the house sent one - a non-200 error page
     * too, because the gateway puts its refusal there. failure is set only when
     * the request itself did not produce a body, and names which half broke.
     */
    public static final class ScoReply {
        public final String body;
        public final String failure;
        ScoReply(String body, String failure) {
            this.body = body;
            this.failure = failure;
        }
    }

    private static String readQuietly(InputStream in) {
        if (in == null) return null;
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) buffer.write(buf, 0, n);
            return buffer.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** Which part of the request failed, in words the note line can show. */
    private static String requestFailure(Throwable t) {
        if (t instanceof SocketTimeoutException) return "the house did not answer (timeout)";
        String message = t == null ? "" : t.getMessage();
        return "the request failed" + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    /**
     * POST /manager/sco/flow: name the caller's flow before the link is
     * answered. The gateway holds the key until it accepts the call and then
     * runs that flow's plan; with nothing posted it keeps the flow its unknown
     * bucket names, so a missed post still leaves a working call.
     *
     * The one field is `flow`. "ivr" is the phone's older word for the built-in
     * receptionist and the caller maps it; every other key is the house's own.
     * Returns the reply as text ({"ok":1,"flow":"...","state":"..."} or
     * {"ok":0,"error":"..."}), or null when the house did not answer. Blocks
     * for up to the read timeout - kept short, because the caller is waiting on
     * the answer - so it belongs on a worker thread.
     */
    public static String scoFlow(Context context, String flow) {
        return scoFlow(context, flow, "");
    }

    public static String scoFlow(Context context, String flow, String machine) {
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            String gateway = text(machine);
            String body = "flow=" + Uri.encode(flow == null ? "" : flow);
            if (!gateway.isEmpty()) body += "&machine=" + Uri.encode(gateway);
            byte[] bytes = body.getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(origin + "/manager/sco/flow").openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(bytes.length);
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            OutputStream out = conn.getOutputStream();
            try { out.write(bytes); } finally { out.close(); }
            if (conn.getResponseCode() != 200) {
                JawnLog.append("flow: name answered " + conn.getResponseCode());
                return null;
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) buffer.write(buf, 0, n);
                return buffer.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            JawnLog.append("flow: request failed: " + t);
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * GET /manager/sco/status: what the gateway is doing and the caller's live
     * transcript. The body is handed back as text for the screening face to
     * parse, because the gateway's shape grows (transcript engines, notes) and
     * a new key there should not need a new APK here.
     *
     * Blocks for up to the read timeout, so it belongs on a worker thread.
     * null means the house did not answer - an ordinary state: the face still
     * shows the caller and its two buttons, and the call service is untouched.
     */
    public static String scoStatus(Context context) {
        return scoStatus(context, "");
    }

    public static String scoStatus(Context context, String machine) {
        Context app = context.getApplicationContext();
        int port = JawnLauncher.getJawnPort(app);
        String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
        HttpURLConnection conn = null;
        try {
            String number = JawnPhoneState.freshNumber(120_000);
            String gateway = text(machine);
            StringBuilder query = new StringBuilder();
            if (number != null && !number.isEmpty()) query.append("number=").append(Uri.encode(number));
            if (!gateway.isEmpty()) {
                if (query.length() > 0) query.append('&');
                query.append("machine=").append(Uri.encode(gateway));
            }
            String suffix = query.length() == 0 ? "" : "?" + query;
            conn = (HttpURLConnection) new URL(origin + "/manager/sco/status" + suffix).openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(4000);
            conn.setRequestMethod("GET");
            String cookie = presidentCookie(app, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            if (conn.getResponseCode() != 200) return null;
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * GET /manager/sco/status, reduced to the two facts a caller-side decision
     * needs: whether the gateway answered, what state it reports, and which
     * flow it is running.
     *
     * This is the cheap proof that the house is really carrying a call. A
     * Bluetooth route alone looks exactly like any headset, and a press must
     * not turn Hold on for a link the gateway is not holding. carrying is the
     * gateway's own `state == in_call`; an unanswered probe is not an error,
     * just no proof.
     */
    public static final class ScoState {
        public final boolean answered;
        public final boolean carrying;
        public final String state;
        public final String flow;
        public final String error;
        ScoState(boolean answered, boolean carrying, String state, String flow, String error) {
            this.answered = answered;
            this.carrying = carrying;
            this.state = state == null ? "" : state;
            this.flow = flow == null ? "" : flow;
            this.error = error == null ? "" : error;
        }
    }

    public static ScoState scoState(Context context) {
        return scoState(context, "");
    }

    public static ScoState scoState(Context context, String machine) {
        String body = scoStatus(context, machine);
        if (body == null) {
            return new ScoState(false, false, "", "", "the gateway did not answer");
        }
        try {
            JSONObject json = new JSONObject(body);
            if (json.optInt("ok", 0) != 1) {
                return new ScoState(true, false, "", "",
                        json.optString("error", "the gateway refused the status request"));
            }
            String state = json.optString("state", "");
            String flow = json.optString("flow", "");
            return new ScoState(true, "in_call".equals(state), state, flow, "");
        } catch (Throwable t) {
            return new ScoState(true, false, "", "", "the gateway's status could not be read");
        }
    }

    /**
     * The app's session cookie, or a fresh one minted from the saved ticket.
     * The ticket page sets the cookie on its response before its own redirect,
     * so a plain request is enough (the same way JawnAutofillService does it).
     */
    static String presidentCookie(Context app, String origin, int port) {
        return presidentCookie(app, origin, port, false);
    }

    /**
     * The app's session cookie, or a fresh one minted from the saved ticket.
     * {@code forceMint} skips the CookieManager cache so a stale cookie that
     * the manager cannot decrypt (a 401 after a restart) is replaced by the
     * ticket's fresh one. The ticket page sets the cookie on its response
     * before its own redirect, so a plain request is enough.
     */
    static String presidentCookie(Context app, String origin, int port, boolean forceMint) {
        if (!forceMint) {
            try {
                String cookie = CookieManager.getInstance().getCookie(origin + "/");
                if (cookie != null && cookie.contains("president=")) return cookie;
            } catch (Throwable ignored) { }
        }
        HttpURLConnection conn = null;
        try {
            String ticket = JawnLauncher.getUiUrl(app, port);
            if (ticket == null || !ticket.contains("/box_office/")) return null;
            conn = (HttpURLConnection) new URL(ticket).openConnection();
            trustHouse(conn, app);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(4000);
            conn.getResponseCode();
            List<String> cookies = conn.getHeaderFields().get("Set-Cookie");
            if (cookies == null) return null;
            for (String raw : cookies) {
                int at = raw.indexOf("president=");
                if (at < 0) continue;
                int end = raw.indexOf(';', at);
                String value = end > 0 ? raw.substring(at, end) : raw.substring(at);
                String withAttrs = end > 0 ? raw.substring(at) : value + "; Secure; HttpOnly";
                try { CookieManager.getInstance().setCookie(origin + "/", withAttrs); } catch (Throwable ignored) { }
                return value;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
        return null;
    }

    /** The house's pinned leaf, or the platform CA store when none is readable.
     *  Also marks the request as the app's own XHR: the manager's CSRF rule
     *  admits a cookie-authenticated state change that carries
     *  X-Requested-With, the same way the WebUI's jQuery calls do. */
    static void trustHouse(HttpURLConnection conn, Context context) {
        JawnThejawn.markNativeRequest(conn);
        if (!(conn instanceof HttpsURLConnection)) return;
        JawnHouseTls.apply((HttpsURLConnection) conn, context);
    }

    /** The ringtone this phone chose, from the facts /manager/phone/sync hands
     *  over. A missing or malformed value falls back to the classic ring. */
    public static String ringtoneFor(Context context) {
        String tone = "notifications/ring.mp3";
        try {
            JSONObject facts = factsOf(context);
            String saved = facts.optString("ringtone", "");
            if (saved != null && !saved.isEmpty()) tone = saved;
        } catch (Throwable ignored) { }
        if (!tone.startsWith("notifications/")) tone = "notifications/" + tone;
        return tone;
    }

    /**
     * Tell the house a call is ringing, so its live-call appointment exists
     * before the hangup. That is what lets the Alarm loop fire for a live call
     * instead of waiting for the record at the end. Best effort and off the
     * main thread; a missed post only leaves the call's usual record.
     */
    public static void notifyRing(final Context context, final String number) {
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                int port = JawnLauncher.getJawnPort(app);
                String origin = "https://" + JawnLauncher.managerHost(app) + ":" + port;
                HttpURLConnection conn = null;
                try {
                    String body = "event=ring&number=" + Uri.encode(number == null ? "" : number)
                            + "&direction=incoming&timestamp=" + System.currentTimeMillis();
                    byte[] bytes = body.getBytes("UTF-8");
                    conn = (HttpURLConnection) new URL(origin + "/manager/phone/call").openConnection();
                    trustHouse(conn, app);
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(3000);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    conn.setFixedLengthStreamingMode(bytes.length);
                    String cookie = presidentCookie(app, origin, port);
                    if (cookie != null && !cookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                    OutputStream out = conn.getOutputStream();
                    try { out.write(bytes); } finally { out.close(); }
                    conn.getResponseCode();
                } catch (Throwable t) {
                    JawnLog.append("ring: could not file the live call: " + t);
                } finally {
                    if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
                }
            }
        }, "jawn-ring").start();
    }

    private static JSONObject factsOf(Context context) {
        try {
            String raw = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FACTS, "");
            if (raw == null || raw.isEmpty()) return new JSONObject();
            return new JSONObject(raw);
        } catch (Throwable t) { return new JSONObject(); }
    }
}
