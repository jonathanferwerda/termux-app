package com.jawnos.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * JawnOS accessibility groundwork.
 *
 * Reads the active window's node tree for apps named in the Configure pill's
 * config (prefs "jawn_accessibility", key "config") and keeps a small ring
 * buffer of text snapshots (key "snapshots") plus a status record (key
 * "status"). DeviceService exposes get/set/status/probe/open_settings.
 *
 * This service only captures; no ingestion/readers are wired yet. Screen text
 * is never logged.
 */
public class JawnAccessibilityService extends AccessibilityService {

    private static final String PREFS = "jawn_accessibility";
    private static final String KEY_CONFIG = "config";
    private static final String KEY_SNAPSHOTS = "snapshots";
    private static final String KEY_STATUS = "status";
    private static final String OWN_PACKAGE = "com.jawnos";

    private static final int DEFAULT_DEBOUNCE_MS = 600;
    private static final int MIN_DEBOUNCE_MS = 100;
    private static final int MAX_DEBOUNCE_MS = 10000;
    private static final int DEFAULT_MAX_NODES = 400;
    private static final int MIN_MAX_NODES = 50;
    private static final int MAX_MAX_NODES = 2000;
    private static final int DEFAULT_KEEP_SNAPSHOTS = 10;
    private static final int MAX_KEEP_SNAPSHOTS = 100;
    private static final int TEXT_CAP = 12000;
    private static final int SNAPSHOT_TEXT_CAP = 8000;
    private static final int PREVIEW_CAP = 300;
    private static final int MAX_DEPTH = 80;

    private static final Object LOCK = new Object();
    private static volatile JawnAccessibilityService instance;
    private volatile boolean connected = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object pendingLock = new Object();
    private final Map<String, Runnable> pending = new HashMap<>();
    private ExecutorService worker;

    @Override
    public void onCreate() {
        super.onCreate();
        worker = Executors.newSingleThreadExecutor();
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        connected = true;
        refreshInfo();
    }

    /** Re-apply the live service info; keeps event coverage broad (no packageNames). */
    void refreshInfo() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.notificationTimeout = 300;
            info.flags = info.flags
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            // Filtering is done in onAccessibilityEvent from the config so the
            // Config pill can add a package without missing its first events.
            info.packageNames = null;
            setServiceInfo(info);
        } catch (Throwable ignored) {
            // The framework can reject an update before the service is bound;
            // the XML config remains in effect.
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !connected) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        CharSequence pkgChars = event.getPackageName();
        final String pkg = pkgChars == null ? "" : pkgChars.toString();
        if (pkg.isEmpty()) return;
        if (OWN_PACKAGE.equals(pkg) || getPackageName().equals(pkg)) return;

        JSONObject cfg = getConfig(this);
        if (!cfg.optBoolean("enabled", true)) return;
        if (configuredApp(cfg, pkg) == null) return;

        incrementEventCount(this);

        final int delay = clamp(cfg.optInt("debounce_ms", DEFAULT_DEBOUNCE_MS),
            MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS);
        synchronized (pendingLock) {
            Runnable previous = pending.remove(pkg);
            if (previous != null) mainHandler.removeCallbacks(previous);
            Runnable run = new Runnable() {
                @Override public void run() {
                    synchronized (pendingLock) { pending.remove(pkg); }
                    scheduleCapture(pkg);
                }
            };
            pending.put(pkg, run);
            mainHandler.postDelayed(run, delay);
        }
    }

    private void scheduleCapture(final String pkg) {
        if (!connected) return;
        final ExecutorService executor = worker;
        if (executor == null) return;
        try {
            executor.execute(new Runnable() {
                @Override public void run() { captureSnapshot(pkg); }
            });
        } catch (Throwable ignored) {
            // Shut down while an event was queued.
        }
    }

    private void captureSnapshot(String pkg) {
        if (!connected) return;
        Context app = getApplicationContext();
        JSONObject cfg = getConfig(app);
        if (!cfg.optBoolean("enabled", true)) return;
        JSONObject appEntry = configuredApp(cfg, pkg);
        if (appEntry == null) return;

        final String label = appEntry.optString("label", pkg);
        final String mode = appEntry.optString("mode", "ledger");
        final boolean includeText = cfg.optBoolean("capture_text", true);
        final int maxNodes = cfg.optInt("max_nodes", DEFAULT_MAX_NODES);
        final int keep = cfg.optInt("keep_snapshots", DEFAULT_KEEP_SNAPSHOTS);

        AccessibilityNodeInfo root = null;
        try {
            if (!connected) return;
            root = getRootInActiveWindow();
            if (root == null) {
                recordError(app, "no_active_window");
                return;
            }
            CaptureResult result = captureRoot(root, includeText, maxNodes);
            long now = System.currentTimeMillis();
            JSONObject snap = new JSONObject();
            snap.put("at", now);
            snap.put("package", pkg);
            snap.put("label", label);
            snap.put("mode", mode);
            snap.put("window_title", result.windowTitle);
            snap.put("line_count", result.lineCount);
            String text = result.text == null ? "" : result.text;
            if (text.length() > SNAPSHOT_TEXT_CAP) text = text.substring(0, SNAPSHOT_TEXT_CAP);
            snap.put("text", text);

            synchronized (LOCK) {
                SharedPreferences p = prefs(app);
                JSONArray arr;
                try {
                    String raw = p.getString(KEY_SNAPSHOTS, null);
                    arr = raw == null ? new JSONArray() : new JSONArray(raw);
                } catch (Throwable t) {
                    arr = new JSONArray();
                }
                arr.put(snap);
                if (arr.length() > keep) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - keep; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                JSONObject st = readStatusLocked(app);
                st.put("last_at", now);
                st.put("last_package", pkg);
                st.put("last_label", label);
                st.put("last_mode", mode);
                st.put("last_error", "");
                p.edit()
                    .putString(KEY_SNAPSHOTS, arr.toString())
                    .putString(KEY_STATUS, st.toString())
                    .apply();
            }
        } catch (Throwable t) {
            recordError(app, safeMessage(t));
        } finally {
            if (root != null) {
                try { root.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public void onInterrupt() {
        cancelPending();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        connected = false;
        cancelPending();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        cancelPending();
        if (worker != null) {
            try { worker.shutdownNow(); } catch (Throwable ignored) {}
            worker = null;
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private void cancelPending() {
        synchronized (pendingLock) {
            for (Runnable r : pending.values()) mainHandler.removeCallbacks(r);
            pending.clear();
        }
    }

    // --- public bridge backing ------------------------------------------------

    public static boolean isConnected() {
        JawnAccessibilityService svc = instance;
        return svc != null && svc.connected;
    }

    /** True when Android has this service enabled (manager list or secure setting). */
    public static boolean isEnabled(Context context) {
        if (context == null) return false;
        try {
            AccessibilityManager am = (AccessibilityManager) context.getApplicationContext()
                .getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                List<AccessibilityServiceInfo> services =
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                if (services != null) {
                    for (AccessibilityServiceInfo info : services) {
                        if (info == null || info.getResolveInfo() == null
                            || info.getResolveInfo().serviceInfo == null) continue;
                        android.content.pm.ServiceInfo si = info.getResolveInfo().serviceInfo;
                        if (context.getPackageName().equals(si.packageName)
                            && JawnAccessibilityService.class.getName().equals(si.name)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            String flat = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat != null) {
                String[] entries = flat.split(":");
                for (String entry : entries) {
                    if (entry == null) continue;
                    String e = entry.trim();
                    if (e.contains(context.getPackageName())
                        && e.contains("JawnAccessibilityService")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static JSONObject getConfig(Context context) {
        JSONObject raw = null;
        try {
            String saved = prefs(context).getString(KEY_CONFIG, null);
            if (saved != null) raw = new JSONObject(saved);
        } catch (Throwable ignored) {}
        return normalizeConfig(raw);
    }

    public static JSONObject setConfig(Context context, JSONObject config) {
        JSONObject normalized = normalizeConfig(config);
        try {
            prefs(context).edit().putString(KEY_CONFIG, normalized.toString()).apply();
        } catch (Throwable ignored) {}
        JawnAccessibilityService svc = instance;
        if (svc != null) svc.refreshInfo();
        return normalized;
    }

    public static JSONObject status(Context context) {
        synchronized (LOCK) {
            return readStatusLocked(context);
        }
    }

    /**
     * The full latest snapshot matching args package/mode (both optional).
     * Returns {found:true, snapshot:{at,package,label,mode,window_title,line_count,text}}
     * or {found:false, snapshot:null}. Used by the house ledger check.
     */
    public static JSONObject latestSnapshot(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        String wantPkg = args == null ? "" : args.optString("package", "").trim();
        String wantMode = args == null ? "" : args.optString("mode", "").trim();
        try {
            JSONArray arr;
            synchronized (LOCK) {
                arr = readSnapshotsLocked(context);
            }
            JSONObject best = null;
            long bestAt = -1;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                if (!wantPkg.isEmpty() && !wantPkg.equals(item.optString("package", ""))) continue;
                if (!wantMode.isEmpty() && !wantMode.equals(item.optString("mode", ""))) continue;
                long at = item.optLong("at", 0);
                if (at >= bestAt) { best = item; bestAt = at; }
            }
            if (best == null) {
                out.put("found", false);
                out.put("snapshot", JSONObject.NULL);
            }
            else {
                out.put("found", true);
                out.put("snapshot", best);
            }
        } catch (Throwable t) {
            try {
                out.put("found", false);
                out.put("snapshot", JSONObject.NULL);
                out.put("error", safeMessage(t));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Installed launchable apps for the Configure pill's tracked-app dropdown. */
    public static JSONObject installedApps(Context context) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = context.getApplicationContext().getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
            java.util.TreeMap<String, JSONObject> sorted = new java.util.TreeMap<>();
            String self = context.getPackageName();
            for (ResolveInfo ri : list) {
                if (ri == null || ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.isEmpty() || pkg.equals(self)) continue;
                String label = "";
                try {
                    CharSequence cs = ri.loadLabel(pm);
                    if (cs != null) label = cs.toString().trim();
                } catch (Throwable ignored) {}
                if (label.isEmpty()) label = pkg;
                JSONObject item = new JSONObject();
                item.put("package", pkg);
                item.put("label", label);
                sorted.put((label + "\u0000" + pkg).toLowerCase(Locale.US), item);
            }
            for (JSONObject item : sorted.values()) arr.put(item);
            out.put("apps", arr);
        } catch (Throwable t) {
            try {
                out.put("apps", arr);
                out.put("error", safeMessage(t));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Snapshots without their full text: summaries for the Configure pill. */
    public static JSONArray snapshotSummaries(Context context) {
        JSONArray out = new JSONArray();
        JSONArray arr;
        synchronized (LOCK) {
            arr = readSnapshotsLocked(context);
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            try {
                JSONObject summary = new JSONObject();
                summary.put("at", item.optLong("at", 0));
                summary.put("package", item.optString("package", ""));
                summary.put("label", item.optString("label", ""));
                summary.put("mode", item.optString("mode", ""));
                summary.put("window_title", item.optString("window_title", ""));
                summary.put("line_count", item.optInt("line_count", 0));
                String text = item.optString("text", "");
                summary.put("preview", text.length() > PREVIEW_CAP
                    ? text.substring(0, PREVIEW_CAP) : text);
                out.put(summary);
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /**
     * Dump the current active window regardless of the configured app list.
     * Errors are reported inside the result object:
     *   {service_connected:false, error:"service_not_enabled", ...}
     *   {service_connected:true, error:"no_active_window", ...}
     * Optional args: screenshot (bool, API 30+), capture_text (bool, default true).
     */
    public static JSONObject probe(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        boolean screenshotWanted = args != null && boolValue(args, "screenshot", false);
        boolean includeText = args == null || boolValue(args, "capture_text", true);
        long capturedAt = System.currentTimeMillis();
        try {
            out.put("captured_at", capturedAt);
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("service_connected", false);
                out.put("error", "service_not_enabled");
                out.put("package", "");
                out.put("window_title", "");
                out.put("text", "");
                out.put("nodes", new JSONArray());
                return out;
            }
            out.put("service_connected", true);
            JSONObject cfg = getConfig(context);
            int maxNodes = cfg.optInt("max_nodes", DEFAULT_MAX_NODES);

            AccessibilityNodeInfo root = null;
            try {
                root = svc.getRootInActiveWindow();
                if (root == null) {
                    out.put("error", "no_active_window");
                    out.put("package", "");
                    out.put("window_title", "");
                    out.put("text", "");
                    out.put("nodes", new JSONArray());
                } else {
                    CaptureResult result = captureRoot(root, includeText, maxNodes);
                    out.put("package", result.packageName);
                    out.put("window_title", result.windowTitle);
                    out.put("line_count", result.lineCount);
                    out.put("text", result.text);
                    out.put("nodes", result.nodes);
                }
            } catch (Throwable t) {
                out.put("error", safeMessage(t));
                if (!out.has("package")) out.put("package", "");
                if (!out.has("window_title")) out.put("window_title", "");
                if (!out.has("text")) out.put("text", "");
                if (!out.has("nodes")) out.put("nodes", new JSONArray());
            } finally {
                if (root != null) {
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
            }

            if (screenshotWanted) {
                if (Build.VERSION.SDK_INT < 30) {
                    out.put("screenshot_error", "screenshot_requires_android_11");
                } else {
                    try {
                        String b64 = takeScreenshotB64(svc);
                        out.put("screenshot_b64", b64);
                    } catch (Throwable t) {
                        out.put("screenshot_error", safeMessage(t));
                    }
                }
            }
            return out;
        } catch (Throwable t) {
            try {
                out.put("service_connected", isConnected());
                out.put("error", safeMessage(t));
                if (!out.has("captured_at")) out.put("captured_at", capturedAt);
            } catch (Throwable ignored) {}
            return out;
        }
    }

    // --- config normalization ------------------------------------------------

    private static JSONObject normalizeConfig(JSONObject raw) {
        JSONObject out = new JSONObject();
        if (raw == null) raw = new JSONObject();
        try {
            out.put("enabled", boolValue(raw, "enabled", true));
            out.put("capture_text", boolValue(raw, "capture_text", true));
            out.put("screenshot_fallback", boolValue(raw, "screenshot_fallback", false));
            out.put("debounce_ms", clamp(intValue(raw, "debounce_ms", DEFAULT_DEBOUNCE_MS),
                MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS));
            out.put("max_nodes", clamp(intValue(raw, "max_nodes", DEFAULT_MAX_NODES),
                MIN_MAX_NODES, MAX_MAX_NODES));
            out.put("keep_snapshots", clamp(intValue(raw, "keep_snapshots", DEFAULT_KEEP_SNAPSHOTS),
                1, MAX_KEEP_SNAPSHOTS));

            LinkedHashMap<String, JSONObject> apps = new LinkedHashMap<>();
            JSONArray rawApps = raw.optJSONArray("apps");
            if (rawApps != null) {
                for (int i = 0; i < rawApps.length(); i++) {
                    JSONObject entry = rawApps.optJSONObject(i);
                    if (entry == null) continue;
                    String pkg = entry.optString("package", "").trim();
                    if (pkg.isEmpty()) continue;
                    String label = entry.optString("label", "").trim();
                    if (label.isEmpty()) label = pkg;
                    String mode = entry.optString("mode", "").trim().toLowerCase(Locale.US);
                    if (!mode.equals("ledger") && !mode.equals("transcript")
                        && !mode.equals("selection") && !mode.equals("probe")) {
                        mode = "ledger";
                    }
                    String account = entry.optString("account", "").trim();
                    if (account.length() > 200) account = account.substring(0, 200);
                    JSONObject normalized = new JSONObject();
                    normalized.put("package", pkg);
                    normalized.put("label", label);
                    normalized.put("mode", mode);
                    normalized.put("account", account);
                    apps.put(pkg, normalized);
                }
            }
            JSONArray appsOut = new JSONArray();
            for (Map.Entry<String, JSONObject> e : apps.entrySet()) {
                appsOut.put(e.getValue());
            }
            out.put("apps", appsOut);
        } catch (Throwable ignored) {}
        return out;
    }

    private static JSONObject configuredApp(JSONObject cfg, String pkg) {
        if (cfg == null || pkg == null) return null;
        JSONArray apps = cfg.optJSONArray("apps");
        if (apps == null) return null;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject entry = apps.optJSONObject(i);
            if (entry != null && pkg.equals(entry.optString("package", ""))) return entry;
        }
        return null;
    }

    private static boolean boolValue(JSONObject o, String key, boolean fallback) {
        if (o == null || !o.has(key) || o.isNull(key)) return fallback;
        Object value = o.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof String) {
            String s = ((String) value).trim().toLowerCase(Locale.US);
            if (s.equals("true")) return true;
            if (s.equals("false")) return false;
        }
        return fallback;
    }

    private static int intValue(JSONObject o, String key, int fallback) {
        if (o == null || !o.has(key) || o.isNull(key)) return fallback;
        Object value = o.opt(key);
        if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return fallback;
            return (int) d;
        }
        if (value instanceof String) {
            try { return Integer.parseInt(((String) value).trim()); }
            catch (Throwable ignored) { return fallback; }
        }
        return fallback;
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    // --- prefs helpers -------------------------------------------------------

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONArray readSnapshotsLocked(Context context) {
        try {
            String raw = prefs(context).getString(KEY_SNAPSHOTS, null);
            if (raw != null) return new JSONArray(raw);
        } catch (Throwable ignored) {}
        return new JSONArray();
    }

    private static JSONObject readStatusLocked(Context context) {
        JSONObject st = new JSONObject();
        try {
            String raw = prefs(context).getString(KEY_STATUS, null);
            if (raw != null) st = new JSONObject(raw);
        } catch (Throwable ignored) {
            st = new JSONObject();
        }
        try {
            if (!st.has("last_at")) st.put("last_at", 0);
            if (!st.has("last_package")) st.put("last_package", "");
            if (!st.has("last_label")) st.put("last_label", "");
            if (!st.has("last_mode")) st.put("last_mode", "");
            if (!st.has("event_count")) st.put("event_count", 0);
            if (!st.has("last_error")) st.put("last_error", "");
        } catch (Throwable ignored) {}
        return st;
    }

    private static void incrementEventCount(Context context) {
        synchronized (LOCK) {
            try {
                JSONObject st = readStatusLocked(context);
                st.put("event_count", st.optInt("event_count", 0) + 1);
                prefs(context).edit().putString(KEY_STATUS, st.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private static void recordError(Context context, String error) {
        synchronized (LOCK) {
            try {
                JSONObject st = readStatusLocked(context);
                String e = error == null ? "" : error;
                if (e.length() > 300) e = e.substring(0, 300);
                st.put("last_error", e);
                prefs(context).edit().putString(KEY_STATUS, st.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "error";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    // --- node capture --------------------------------------------------------

    private static class CaptureResult {
        String packageName = "";
        String windowTitle = "";
        String text = "";
        int lineCount = 0;
        JSONArray nodes = new JSONArray();
    }

    private static CaptureResult captureRoot(AccessibilityNodeInfo root, boolean includeText,
            int maxNodes) throws Exception {
        CaptureResult result = new CaptureResult();
        result.packageName = str(root.getPackageName());
        try {
            AccessibilityWindowInfo window = root.getWindow();
            if (window != null) result.windowTitle = str(window.getTitle());
        } catch (Throwable ignored) {}
        JSONArray nodes = new JSONArray();
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        int[] visited = {0};
        walkNode(root, 0, maxNodes, includeText,
            nodes, lines, visited);
        String[] built = buildText(lines, TEXT_CAP);
        result.text = built[0];
        try { result.lineCount = Integer.parseInt(built[1]); }
        catch (Throwable ignored) { result.lineCount = 0; }
        result.nodes = nodes;
        return result;
    }

    private static void walkNode(AccessibilityNodeInfo node, int depth, int maxNodes,
            boolean includeText, JSONArray nodes, LinkedHashSet<String> lines,
            int[] visited) throws Exception {
        if (node == null || depth > MAX_DEPTH) return;
        if (nodes.length() >= maxNodes) return;
        if (visited[0] >= Math.min(8000, maxNodes * 8)) return;
        visited[0]++;
        if (node.isPassword()) return;

        String text = includeText ? str(node.getText()) : "";
        String desc = includeText ? str(node.getContentDescription()) : "";
        String viewId = str(node.getViewIdResourceName());
        String cls = str(node.getClassName());
        boolean clickable = node.isClickable();
        boolean editable = node.isEditable();
        Rect rect = new Rect();
        try { node.getBoundsInScreen(rect); } catch (Throwable ignored) {}

        boolean nonEmpty = !text.isEmpty() || !desc.isEmpty() || !viewId.isEmpty()
            || editable || clickable;
        if (nonEmpty) {
            JSONObject item = new JSONObject();
            item.put("text", text);
            item.put("description", desc);
            item.put("view_id", viewId);
            item.put("class", cls);
            JSONArray bounds = new JSONArray();
            bounds.put(rect.left);
            bounds.put(rect.top);
            bounds.put(rect.right);
            bounds.put(rect.bottom);
            item.put("bounds", bounds);
            item.put("clickable", clickable);
            item.put("editable", editable);
            item.put("password", false);
            nodes.put(item);

            if (!text.isEmpty()) lines.add(text);
            if (!desc.isEmpty()) lines.add(desc);
        }

        if (nodes.length() >= maxNodes) return;
        int count = 0;
        try { count = node.getChildCount(); } catch (Throwable ignored) {}
        for (int i = 0; i < count; i++) {
            if (nodes.length() >= maxNodes) break;
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) walkNode(child, depth + 1, maxNodes, includeText,
                    nodes, lines, visited);
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static String[] buildText(LinkedHashSet<String> lines, int cap) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String line : lines) {
            if (line == null || line.isEmpty()) continue;
            int separator = sb.length() > 0 ? 1 : 0;
            if (sb.length() + separator + line.length() > cap) {
                int room = cap - sb.length() - separator;
                if (room > 0) {
                    if (separator == 1) sb.append('\n');
                    sb.append(line, 0, Math.min(line.length(), room));
                    count++;
                }
                break;
            }
            if (separator == 1) sb.append('\n');
            sb.append(line);
            count++;
        }
        return new String[]{ sb.toString(), String.valueOf(count) };
    }

    private static String str(CharSequence value) {
        if (value == null) return "";
        return value.toString().trim();
    }

    // --- screenshot (API 30+) ------------------------------------------------

    private static String takeScreenshotB64(final JawnAccessibilityService svc) throws Exception {
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("screenshot_requires_android_11");
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] b64 = new String[1];
        final String[] error = new String[1];
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            svc.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, executor,
                new AccessibilityService.TakeScreenshotCallback() {
                    @Override public void onSuccess(AccessibilityService.ScreenshotResult screen) {
                        HardwareBuffer buffer = null;
                        Bitmap wrapped = null;
                        try {
                            buffer = screen.getHardwareBuffer();
                            if (buffer == null) throw new IllegalStateException("empty_screenshot");
                            wrapped = Bitmap.wrapHardwareBuffer(buffer, screen.getColorSpace());
                            if (wrapped == null) throw new IllegalStateException("screenshot_bitmap_failed");
                            Bitmap soft = wrapped.copy(Bitmap.Config.ARGB_8888, false);
                            if (soft == null) throw new IllegalStateException("screenshot_copy_failed");
                            try {
                                ByteArrayOutputStream out = new ByteArrayOutputStream();
                                if (!soft.compress(Bitmap.CompressFormat.JPEG, 80, out)) {
                                    throw new IllegalStateException("screenshot_compress_failed");
                                }
                                b64[0] = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                            } finally {
                                try { soft.recycle(); } catch (Throwable ignored) {}
                            }
                        } catch (Throwable t) {
                            error[0] = safeMessage(t);
                        } finally {
                            if (wrapped != null) {
                                try { wrapped.recycle(); } catch (Throwable ignored) {}
                            }
                            if (buffer != null) {
                                try { buffer.close(); } catch (Throwable ignored) {}
                            }
                            latch.countDown();
                        }
                    }

                    @Override public void onFailure(int errorCode) {
                        error[0] = "screenshot_failed_" + errorCode;
                        latch.countDown();
                    }
                });
            boolean done;
            try {
                done = latch.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (!done) throw new IllegalStateException("screenshot_timeout");
            if (b64[0] == null) {
                throw new IllegalStateException(error[0] != null ? error[0] : "screenshot_failed");
            }
            return b64[0];
        } finally {
            try { executor.shutdownNow(); } catch (Throwable ignored) {}
        }
    }
}
