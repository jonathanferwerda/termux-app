package com.jawnos.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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
 * JawnOS accessibility bridge.
 *
 * Reads the active window's node tree for apps named in the Configure pill's
 * config (prefs "jawn_accessibility", key "config") and keeps a small ring
 * buffer of text snapshots (key "snapshots"), a status record (key "status")
 * and a metadata-only audit ring (key "audit": at/package/mode/ok/error, never
 * screen text). DeviceService exposes get/set/status/probe/snapshot/apps/
 * open_settings plus context (on-demand read, no snapshot/status) and action
 * (click/set_text/scroll/global actions on the active window).
 *
 * Config supports paused, blocked_packages (never captured/probed/read),
 * redact_fields (password/editable field text withheld), retention_minutes
 * (snapshot age cap) and audit_keep. regionText() extracts deduped text from
 * nodes intersecting a screen box for circle-to-look's accessibility
 * preference. Screen text is never logged, and the audit ring never carries it.
 */
public class JawnAccessibilityService extends AccessibilityService {

    private static final String PREFS = "jawn_accessibility";
    private static final String KEY_CONFIG = "config";
    private static final String KEY_SNAPSHOTS = "snapshots";
    private static final String KEY_STATUS = "status";
    private static final String KEY_AUDIT = "audit";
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
    private static final int DEFAULT_AUDIT_KEEP = 50;
    private static final int MIN_AUDIT_KEEP = 1;
    private static final int MAX_AUDIT_KEEP = 500;
    private static final int MAX_RETENTION_MINUTES = 10080;
    private static final int MAX_BLOCKED_PACKAGES = 100;
    private static final int MAX_PACKAGE_LEN = 200;
    private static final int REGION_TEXT_CAP = 6000;

    private static final Object LOCK = new Object();
    private static volatile JawnAccessibilityService instance;
    private volatile boolean connected = false;

    // The gaze cursor: one small accessibility overlay that the eye-tracking
    // page moves through DeviceService's pointer.move call. It hides itself
    // when the gaze stops so a locked face leaves no cursor behind.
    private static View gazePointer;
    private static WindowManager gazePointerWm;
    private static WindowManager.LayoutParams gazePointerLp;
    private static int gazePointerSize;
    private static final Handler gazePointerHandler = new Handler(Looper.getMainLooper());
    private static final Runnable gazePointerHide = new Runnable() {
        @Override public void run() { hideGazePointerNow(); }
    };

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
        if (cfg.optBoolean("paused", false)) return;
        if (isBlockedPackage(cfg, pkg)) return;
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

    /**
     * The active window when it belongs to the tracked app, otherwise the first
     * non-overlay window for that package. Roots that are not chosen are put in
     * spare so the caller can recycle them.
     */
    private AccessibilityNodeInfo captureRootFor(String pkg, List<AccessibilityNodeInfo> spare) {
        AccessibilityNodeInfo active = null;
        try { active = getRootInActiveWindow(); } catch (Throwable ignored) {}
        if (active != null) {
            if (JawnAccessibilityWindows.belongsTo(pkg, str(active.getPackageName()))) return active;
            spare.add(active);
        }
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    int type = 0;
                    try { type = w.getType(); } catch (Throwable ignored) {}
                    if (JawnAccessibilityWindows.isOverlay(type, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) continue;
                    AccessibilityNodeInfo r = null;
                    try { r = w.getRoot(); } catch (Throwable ignored) {}
                    if (r == null) continue;
                    boolean dup = false;
                    for (AccessibilityNodeInfo existing : spare) {
                        if (existing == r) { dup = true; break; }
                    }
                    if (dup) continue;
                    if (JawnAccessibilityWindows.belongsTo(pkg, str(r.getPackageName()))) return r;
                    spare.add(r);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void captureSnapshot(String pkg) {
        if (!connected) return;
        Context app = getApplicationContext();
        JSONObject cfg = getConfig(app);
        if (!cfg.optBoolean("enabled", true)) return;
        if (cfg.optBoolean("paused", false)) return;
        if (isBlockedPackage(cfg, pkg)) return;
        JSONObject appEntry = configuredApp(cfg, pkg);
        if (appEntry == null) return;

        final String label = appEntry.optString("label", pkg);
        final String mode = appEntry.optString("mode", "ledger");
        final boolean includeText = cfg.optBoolean("capture_text", true);
        final boolean redactFields = cfg.optBoolean("redact_fields", true);
        final int maxNodes = cfg.optInt("max_nodes", DEFAULT_MAX_NODES);
        final int keep = cfg.optInt("keep_snapshots", DEFAULT_KEEP_SNAPSHOTS);
        final int retention = cfg.optInt("retention_minutes", 0);

        AccessibilityNodeInfo root = null;
        final List<AccessibilityNodeInfo> spare = new ArrayList<>();
        try {
            if (!connected) return;
            root = captureRootFor(pkg, spare);
            if (root == null) {
                recordAudit(app, pkg, mode, false, "not_in_foreground");
                return;
            }
            String rootPkg = str(root.getPackageName());
            if (!JawnAccessibilityWindows.belongsTo(pkg, rootPkg)) {
                recordAudit(app, pkg, mode, false, "wrong_window");
                return;
            }
            if (isBlockedPackage(cfg, pkg) || isBlockedPackage(cfg, rootPkg)) {
                return;
            }
            CaptureResult result = captureRoot(root, includeText, redactFields, maxNodes);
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
                JSONArray arr = readSnapshotsLocked(app, retention, now);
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
            recordAudit(app, pkg, mode, true, "");
        } catch (Throwable t) {
            String msg = safeMessage(t);
            recordError(app, msg);
            recordAudit(app, pkg, mode, false, msg);
        } finally {
            if (root != null) {
                try { root.recycle(); } catch (Throwable ignored) {}
            }
            for (AccessibilityNodeInfo extra : spare) {
                try { extra.recycle(); } catch (Throwable ignored) {}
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
        hideGazePointerNow();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        cancelPending();
        hideGazePointerNow();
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

    /**
     * Every stored snapshot matching args package/mode (both optional), oldest
     * first, at most args.limit (default 20, capped 50). A scroll is a sequence
     * of viewports, not only the newest one, and the ring already holds them;
     * nothing new is captured here. The text is the same shape latestSnapshot
     * returns, so a caller can read the sequence and diff it itself.
     * Returns {found:N, snapshots:[{at,package,label,mode,window_title,line_count,text}]}.
     */
    public static JSONObject snapshots(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        String wantPkg = args == null ? "" : args.optString("package", "").trim();
        String wantMode = args == null ? "" : args.optString("mode", "").trim();
        int limit = args == null ? 20 : args.optInt("limit", 20);
        if (limit < 1) limit = 1;
        if (limit > 50) limit = 50;
        try {
            JSONArray arr;
            synchronized (LOCK) {
                arr = readSnapshotsLocked(context);
            }
            ArrayList<JSONObject> picked = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                if (!wantPkg.isEmpty() && !wantPkg.equals(item.optString("package", ""))) continue;
                if (!wantMode.isEmpty() && !wantMode.equals(item.optString("mode", ""))) continue;
                picked.add(item);
            }
            Collections.sort(picked, new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) {
                    long x = a.optLong("at", 0);
                    long y = b.optLong("at", 0);
                    return (x < y) ? -1 : (x > y ? 1 : 0);
                }
            });
            JSONArray list = new JSONArray();
            int start = Math.max(0, picked.size() - limit);
            for (int i = start; i < picked.size(); i++) {
                JSONObject item = picked.get(i);
                // The whole sequence crosses the bridge in one reply. Screen text
                // is bounded per snapshot so twenty viewports cannot become a
                // megabyte of JSON on a phone that is already busy.
                JSONObject copy = new JSONObject();
                copy.put("at", item.optLong("at", 0));
                copy.put("package", item.optString("package", ""));
                copy.put("label", item.optString("label", ""));
                copy.put("mode", item.optString("mode", ""));
                copy.put("window_title", item.optString("window_title", ""));
                copy.put("line_count", item.optInt("line_count", 0));
                String text = item.optString("text", "");
                if (text.length() > 8000) text = text.substring(0, 8000);
                copy.put("text", text);
                list.put(copy);
            }
            out.put("found", list.length());
            out.put("snapshots", list);
        } catch (Throwable t) {
            try {
                out.put("found", 0);
                out.put("snapshots", new JSONArray());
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
     * Metadata-only audit ring summaries ({at, package, mode, ok, error}),
     * never screen text. Mirrors the snapshot summary shape.
     */
    public static JSONArray auditSummaries(Context context) {
        JSONArray out = new JSONArray();
        JSONArray arr;
        synchronized (LOCK) {
            arr = readAuditLocked(context);
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            try {
                JSONObject summary = new JSONObject();
                summary.put("at", item.optLong("at", 0));
                summary.put("package", item.optString("package", ""));
                summary.put("mode", item.optString("mode", ""));
                summary.put("ok", item.optBoolean("ok", false));
                summary.put("error", item.optString("error", ""));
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
            boolean redactFields = cfg.optBoolean("redact_fields", true);
            int maxNodes = cfg.optInt("max_nodes", DEFAULT_MAX_NODES);
            String requestedPkg = args == null ? "" : args.optString("package", "").trim();
            if (!requestedPkg.isEmpty() && isBlockedPackage(cfg, requestedPkg)) {
                out.put("error", "blocked_package");
                out.put("package", requestedPkg);
                out.put("window_title", "");
                out.put("line_count", 0);
                out.put("text", "");
                out.put("nodes", new JSONArray());
                return out;
            }

            AccessibilityNodeInfo root = null;
            boolean blocked = false;
            try {
                root = svc.getRootInActiveWindow();
                if (root == null) {
                    out.put("error", "no_active_window");
                    out.put("package", "");
                    out.put("window_title", "");
                    out.put("line_count", 0);
                    out.put("text", "");
                    out.put("nodes", new JSONArray());
                } else {
                    String rootPkg = str(root.getPackageName());
                    if (isBlockedPackage(cfg, rootPkg)) {
                        blocked = true;
                        out.put("error", "blocked_package");
                        out.put("package", rootPkg);
                        out.put("window_title", "");
                        out.put("line_count", 0);
                        out.put("text", "");
                        out.put("nodes", new JSONArray());
                    } else {
                        CaptureResult result = captureRoot(root, includeText, redactFields, maxNodes);
                        out.put("package", result.packageName);
                        out.put("window_title", result.windowTitle);
                        out.put("line_count", result.lineCount);
                        out.put("text", result.text);
                        out.put("nodes", result.nodes);
                    }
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

            if (screenshotWanted && !blocked) {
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

    /**
     * On-demand active-window read for screen-aware use (Guide). Returns a
     * probe-like object; never stores a snapshot, never updates status, and
     * never writes screen text to the audit ring. Works when the service is
     * connected regardless of enabled/paused, but respects blocked_packages
     * and redact_fields. Optional args: package, screenshot, capture_text.
     */
    public static JSONObject context(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        boolean screenshotWanted = args != null && boolValue(args, "screenshot", false);
        long capturedAt = System.currentTimeMillis();
        String auditPkg = "";
        try {
            out.put("captured_at", capturedAt);
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("service_connected", false);
                out.put("error", "service_not_enabled");
                out.put("package", "");
                out.put("window_title", "");
                out.put("line_count", 0);
                out.put("text", "");
                out.put("nodes", new JSONArray());
                recordAudit(context, "", "context", false, "service_not_enabled");
                return out;
            }
            out.put("service_connected", true);
            JSONObject cfg = getConfig(context);
            boolean redactFields = cfg.optBoolean("redact_fields", true);
            boolean includeText = args == null
                ? cfg.optBoolean("capture_text", true)
                : boolValue(args, "capture_text", cfg.optBoolean("capture_text", true));
            int maxNodes = cfg.optInt("max_nodes", DEFAULT_MAX_NODES);
            String requestedPkg = args == null ? "" : args.optString("package", "").trim();
            if (!requestedPkg.isEmpty() && isBlockedPackage(cfg, requestedPkg)) {
                out.put("error", "blocked_package");
                out.put("package", requestedPkg);
                out.put("window_title", "");
                out.put("line_count", 0);
                out.put("text", "");
                out.put("nodes", new JSONArray());
                recordAudit(context, requestedPkg, "context", false, "blocked_package");
                return out;
            }

            AccessibilityNodeInfo root = null;
            boolean blocked = false;
            try {
                root = topApplicationRoot(svc, cfg);
                if (root == null) {
                    out.put("error", "no_active_window");
                    out.put("package", "");
                    out.put("window_title", "");
                    out.put("line_count", 0);
                    out.put("text", "");
                    out.put("nodes", new JSONArray());
                } else {
                    String rootPkg = str(root.getPackageName());
                    auditPkg = rootPkg;
                    if (isBlockedPackage(cfg, rootPkg)) {
                        blocked = true;
                        out.put("error", "blocked_package");
                        out.put("package", rootPkg);
                        out.put("window_title", "");
                        out.put("line_count", 0);
                        out.put("text", "");
                        out.put("nodes", new JSONArray());
                    } else {
                        CaptureResult result = captureRoot(root, includeText, redactFields, maxNodes);
                        JSONObject appEntry = configuredApp(cfg, result.packageName);
                        out.put("package", result.packageName);
                        out.put("label", appEntry == null ? "" : appEntry.optString("label", ""));
                        out.put("window_title", result.windowTitle);
                        out.put("line_count", result.lineCount);
                        out.put("text", result.text);
                        out.put("selection", result.selection);
                        out.put("nodes", result.nodes);
                    }
                }
            } catch (Throwable t) {
                out.put("error", safeMessage(t));
                if (!out.has("package")) out.put("package", "");
                if (!out.has("window_title")) out.put("window_title", "");
                if (!out.has("line_count")) out.put("line_count", 0);
                if (!out.has("text")) out.put("text", "");
                if (!out.has("nodes")) out.put("nodes", new JSONArray());
            } finally {
                if (root != null) {
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
            }

            if (screenshotWanted && !blocked) {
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
            String pkg = out.optString("package", auditPkg);
            if (!out.has("error")) recordAudit(context, pkg, "context", true, "");
            else recordAudit(context, pkg, "context", false, out.optString("error", ""));
            return out;
        } catch (Throwable t) {
            try {
                out.put("service_connected", isConnected());
                out.put("error", safeMessage(t));
                if (!out.has("captured_at")) out.put("captured_at", capturedAt);
            } catch (Throwable ignored) {}
            try { recordAudit(context, auditPkg, "context", false, safeMessage(t)); }
            catch (Throwable ignored) {}
            return out;
        }
    }

    /**
     * Perform one accessibility action on the active window: click, set_text,
     * scroll_forward, scroll_backward (or scroll+direction), back, home,
     * recents. Selectors match exact text/contentDescription or resource_id.
     * Never throws; the supplied set_text value is never logged or audited.
     */
    public static JSONObject performAction(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        String action = args == null ? "" : args.optString("action", "").trim().toLowerCase(Locale.US);
        String pkg = "";
        try {
            out.put("action", action);
            out.put("ok", false);
            if (!"click".equals(action) && !"set_text".equals(action)
                && !"scroll_forward".equals(action) && !"scroll_backward".equals(action)
                && !"scroll".equals(action) && !"back".equals(action)
                && !"home".equals(action) && !"recents".equals(action)) {
                String err = action.isEmpty() ? "missing_action" : "unknown_action";
                out.put("error", err);
                recordAudit(context, pkg, "action", false, err);
                return out;
            }
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("error", "service_not_enabled");
                recordAudit(context, pkg, "action", false, "service_not_enabled");
                return out;
            }
            JSONObject cfg = getConfig(context);

            if ("back".equals(action) || "home".equals(action) || "recents".equals(action)) {
                int global = "back".equals(action) ? GLOBAL_ACTION_BACK
                    : ("home".equals(action) ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_RECENTS);
                try {
                    AccessibilityNodeInfo root = svc.getRootInActiveWindow();
                    if (root != null) {
                        try { pkg = str(root.getPackageName()); }
                        finally { try { root.recycle(); } catch (Throwable ignored) {} }
                    }
                } catch (Throwable ignored) {}
                if (!pkg.isEmpty() && isBlockedPackage(cfg, pkg)) {
                    out.put("error", "blocked_package");
                    recordAudit(context, pkg, "action", false, "blocked_package");
                    return out;
                }
                boolean ok = false;
                try {
                    ok = svc.performGlobalAction(global);
                } catch (Throwable ignored) {}
                out.put("ok", ok);
                if (ok) out.put("matched", "global");
                else out.put("error", "global_action_failed");
                recordAudit(context, pkg, "action", ok, ok ? "" : "global_action_failed");
                return out;
            }

            boolean setText = "set_text".equals(action);
            String resourceId = args.optString("resource_id", "").trim();
            String textArg = args.has("text") && !args.isNull("text")
                ? args.optString("text", "") : null;
            String descArg = args.optString("description", "").trim();
            String direction = args.optString("direction", "").trim().toLowerCase(Locale.US);
            if (setText && textArg == null) {
                out.put("error", "missing_text");
                recordAudit(context, pkg, "action", false, "missing_text");
                return out;
            }
            if ("scroll".equals(action)) {
                if ("backward".equals(direction)) action = "scroll_backward";
                else if ("forward".equals(direction)) action = "scroll_forward";
                else {
                    out.put("action", action);
                    out.put("error", "unknown_direction");
                    recordAudit(context, pkg, "action", false, "unknown_direction");
                    return out;
                }
                out.put("action", action);
            }

            ArrayList<AccessibilityNodeInfo> roots = new ArrayList<>();
            AccessibilityNodeInfo matched = null;
            String matchedBy = "";
            boolean blocked = false;
            try {
                AccessibilityNodeInfo active = null;
                try { active = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
                if (active != null) roots.add(active);
                try {
                    List<AccessibilityWindowInfo> windows = svc.getWindows();
                    if (windows != null) {
                        for (AccessibilityWindowInfo w : windows) {
                            if (w == null) continue;
                            AccessibilityNodeInfo r = null;
                            try { r = w.getRoot(); } catch (Throwable ignored) {}
                            if (r == null) continue;
                            boolean dup = false;
                            for (AccessibilityNodeInfo existing : roots) {
                                if (existing == r) { dup = true; break; }
                            }
                            if (dup) { try { r.recycle(); } catch (Throwable ignored) {} }
                            else roots.add(r);
                        }
                    }
                } catch (Throwable ignored) {}

                String wantResource = resourceId;
                String wantText = setText ? null : textArg;
                String wantDesc = setText ? null : descArg;
                boolean wantEditable = setText && resourceId.isEmpty();
                String matchBy;
                if (!resourceId.isEmpty()) matchBy = "resource_id";
                else if (setText) matchBy = "editable";
                else if (textArg != null && !textArg.isEmpty()) matchBy = "text";
                else if (!descArg.isEmpty()) matchBy = "description";
                else {
                    out.put("error", "missing_selector");
                    recordAudit(context, pkg, "action", false, "missing_selector");
                    return out;
                }

                for (AccessibilityNodeInfo root : roots) {
                    if (root == null) continue;
                    String rootPkg = str(root.getPackageName());
                    if (pkg.isEmpty()) pkg = rootPkg;
                    if (isBlockedPackage(cfg, rootPkg)) { blocked = true; break; }
                    int[] visited = {0};
                    AccessibilityNodeInfo found = findActionNode(root, 0, wantResource,
                        wantText, wantDesc, wantEditable, visited);
                    if (found != null) {
                        matched = found;
                        matchedBy = matchBy;
                        break;
                    }
                }
                if (blocked) {
                    out.put("error", "blocked_package");
                    recordAudit(context, pkg, "action", false, "blocked_package");
                    return out;
                }
                if (matched == null) {
                    out.put("error", "node_not_found");
                    recordAudit(context, pkg, "action", false, "node_not_found");
                    return out;
                }
                boolean ok = false;
                try {
                    if (setText) {
                        android.os.Bundle bundle = new android.os.Bundle();
                        bundle.putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            textArg);
                        ok = matched.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle);
                    } else if ("click".equals(action)) {
                        ok = matched.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    } else if ("scroll_forward".equals(action)) {
                        ok = matched.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                    } else if ("scroll_backward".equals(action)) {
                        ok = matched.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                    }
                } catch (Throwable ignored) {}
                out.put("ok", ok);
                if (ok) out.put("matched", matchedBy);
                else out.put("error", "action_failed");
                recordAudit(context, pkg, "action", ok, ok ? "" : "action_failed");
                return out;
            } finally {
                for (AccessibilityNodeInfo root : roots) {
                    if (root == null) continue;
                    if (root == matched) continue;
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
                if (matched != null) {
                    try { matched.recycle(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("action", action);
                out.put("error", safeMessage(t));
            } catch (Throwable ignored) {}
            try { recordAudit(context, pkg, "action", false, safeMessage(t)); }
            catch (Throwable ignored) {}
            return out;
        }
    }

    // --- gaze cursor --------------------------------------------------------

    /** Move the accessibility gaze cursor to a normalized display point. */
    public static JSONObject pointerMove(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("error", "service_not_enabled");
                return out;
            }
            double x = args == null ? Double.NaN : args.optDouble("x", Double.NaN);
            double y = args == null ? Double.NaN : args.optDouble("y", Double.NaN);
            if (!JawnPointerMath.validFraction(x) || !JawnPointerMath.validFraction(y)) {
                out.put("error", "invalid_point");
                return out;
            }
            int[] size = JawnDisplayMetrics.fullSize(context);
            int px = JawnPointerMath.pixelFor(x, size[0]);
            int py = JawnPointerMath.pixelFor(y, size[1]);
            svc.showGazePointer(px, py);
            out.put("ok", true);
            out.put("x", px);
            out.put("y", py);
            out.put("width", size[0]);
            out.put("height", size[1]);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", safeMessage(t)); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Hide the gaze cursor at once (eye tracking stopped). */
    public static JSONObject pointerHide(Context context) {
        JSONObject out = new JSONObject();
        try {
            gazePointerHandler.post(gazePointerHide);
            out.put("ok", true);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", safeMessage(t)); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Tap or long-press the display at a normalized point through the gesture API. */
    public static JSONObject pointerClick(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("error", "service_not_enabled");
                return out;
            }
            double x = args == null ? Double.NaN : args.optDouble("x", Double.NaN);
            double y = args == null ? Double.NaN : args.optDouble("y", Double.NaN);
            if (!JawnPointerMath.validFraction(x) || !JawnPointerMath.validFraction(y)) {
                out.put("error", "invalid_point");
                return out;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                out.put("error", "gesture_unavailable");
                return out;
            }
            boolean right = args != null && "right".equalsIgnoreCase(args.optString("button", "left"));
            int[] size = JawnDisplayMetrics.fullSize(context);
            int px = JawnPointerMath.pixelFor(x, size[0]);
            int py = JawnPointerMath.pixelFor(y, size[1]);
            svc.showGazePointer(px, py);
            Path path = new Path();
            path.moveTo(px, py);
            JSONObject sent = dispatchGazeGesture(svc, path, right ? 650L : 60L);
            if (!sent.optBoolean("ok", false)) {
                out.put("error", sent.optString("error", "gesture_refused"));
                return out;
            }
            out.put("ok", true);
            out.put("x", px);
            out.put("y", py);
            out.put("width", size[0]);
            out.put("height", size[1]);
            if (right) out.put("button", "right");
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", safeMessage(t)); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Drag the display from one normalized point to another as one gesture. */
    public static JSONObject pointerDrag(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) {
                out.put("error", "service_not_enabled");
                return out;
            }
            double x = args == null ? Double.NaN : args.optDouble("x", Double.NaN);
            double y = args == null ? Double.NaN : args.optDouble("y", Double.NaN);
            double tx = args == null ? Double.NaN : args.optDouble("to_x", Double.NaN);
            double ty = args == null ? Double.NaN : args.optDouble("to_y", Double.NaN);
            if (!JawnPointerMath.validFraction(x) || !JawnPointerMath.validFraction(y)
                || !JawnPointerMath.validFraction(tx) || !JawnPointerMath.validFraction(ty)) {
                out.put("error", "invalid_point");
                return out;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                out.put("error", "gesture_unavailable");
                return out;
            }
            int[] size = JawnDisplayMetrics.fullSize(context);
            int px = JawnPointerMath.pixelFor(x, size[0]);
            int py = JawnPointerMath.pixelFor(y, size[1]);
            int ex = JawnPointerMath.pixelFor(tx, size[0]);
            int ey = JawnPointerMath.pixelFor(ty, size[1]);
            svc.showGazePointer(px, py);
            Path path = new Path();
            path.moveTo(px, py);
            path.lineTo(ex, ey);
            JSONObject sent = dispatchGazeGesture(svc, path, 700L);
            if (!sent.optBoolean("ok", false)) {
                out.put("error", sent.optString("error", "gesture_refused"));
                return out;
            }
            svc.showGazePointer(ex, ey);
            out.put("ok", true);
            out.put("x", ex);
            out.put("y", ey);
            out.put("from_x", px);
            out.put("from_y", py);
            out.put("width", size[0]);
            out.put("height", size[1]);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", safeMessage(t)); } catch (Throwable ignored) {}
        }
        return out;
    }

    private static JSONObject dispatchGazeGesture(final JawnAccessibilityService svc, final Path path, final long durationMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            final GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build();
            final CountDownLatch done = new CountDownLatch(1);
            final boolean[] completed = new boolean[1];
            svc.mainHandler.post(new Runnable() {
                @Override public void run() {
                    boolean queued = false;
                    try {
                        queued = svc.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
                            @Override public void onCompleted(GestureDescription g) {
                                completed[0] = true;
                                done.countDown();
                            }
                            @Override public void onCancelled(GestureDescription g) {
                                completed[0] = false;
                                done.countDown();
                            }
                        }, null);
                    } catch (Throwable ignored) {
                        queued = false;
                    }
                    if (!queued) {
                        completed[0] = false;
                        done.countDown();
                    }
                }
            });
            boolean finished;
            try {
                finished = done.await(Math.max(1500L, durationMs + 1200L), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                out.put("error", "gesture_interrupted");
                return out;
            }
            if (!finished) { out.put("error", "gesture_timeout"); return out; }
            if (!completed[0]) { out.put("error", "gesture_refused"); return out; }
            out.put("ok", true);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", safeMessage(t)); } catch (Throwable ignored) {}
        }
        return out;
    }

    private void showGazePointer(final int px, final int py) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (gazePointer == null) {
                        float density = getResources().getDisplayMetrics().density;
                        gazePointerSize = Math.max(24, Math.round(26f * density));
                        View v = new View(JawnAccessibilityService.this);
                        GradientDrawable d = new GradientDrawable();
                        d.setShape(GradientDrawable.OVAL);
                        d.setColor(0xFFFFCC00);
                        d.setStroke(Math.max(2, Math.round(2f * density)), 0xFF101010);
                        v.setBackground(d);
                        v.setAlpha(0.92f);
                        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            gazePointerSize, gazePointerSize,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.TOP | Gravity.START;
                        wm.addView(v, lp);
                        gazePointer = v;
                        gazePointerWm = wm;
                        gazePointerLp = lp;
                    }
                    gazePointerLp.x = px - gazePointerSize / 2;
                    gazePointerLp.y = py - gazePointerSize / 2;
                    gazePointerWm.updateViewLayout(gazePointer, gazePointerLp);
                    gazePointerHandler.removeCallbacks(gazePointerHide);
                    gazePointerHandler.postDelayed(gazePointerHide, 2500L);
                } catch (Throwable t) {
                    hideGazePointerNow();
                }
            }
        });
    }

    private static void hideGazePointerNow() {
        gazePointerHandler.removeCallbacks(gazePointerHide);
        try {
            if (gazePointerWm != null && gazePointer != null) gazePointerWm.removeView(gazePointer);
        } catch (Throwable ignored) { }
        gazePointer = null;
        gazePointerWm = null;
        gazePointerLp = null;
        gazePointerSize = 0;
    }

    private static AccessibilityNodeInfo findActionNode(AccessibilityNodeInfo node, int depth,
            String wantResource, String wantText, String wantDesc, boolean wantEditable,
            int[] visited) {
        if (node == null || depth > MAX_DEPTH) return null;
        if (visited[0] >= 8000) return null;
        visited[0]++;
        try {
            String text = str(node.getText());
            String desc = str(node.getContentDescription());
            String vid = str(node.getViewIdResourceName());
            boolean match;
            if (wantResource != null && !wantResource.isEmpty()) {
                match = wantResource.equals(vid);
            } else if (wantEditable) {
                match = node.isEditable();
            } else if (wantText != null && !wantText.isEmpty()) {
                match = wantText.equals(text) || wantText.equals(desc);
            } else if (wantDesc != null && !wantDesc.isEmpty()) {
                match = wantDesc.equals(desc);
            } else {
                match = false;
            }
            if (match) return node;
        } catch (Throwable ignored) {}
        int count = 0;
        try { count = node.getChildCount(); } catch (Throwable ignored) {}
        for (int i = 0; i < count; i++) {
            if (visited[0] >= 8000) return null;
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child == null) continue;
                AccessibilityNodeInfo found = findActionNode(child, depth + 1, wantResource,
                    wantText, wantDesc, wantEditable, visited);
                if (found != null) {
                    if (found != child) {
                        try { child.recycle(); } catch (Throwable ignored) {}
                    }
                    return found;
                }
            } catch (Throwable ignored) {
            }
            if (child != null) {
                try { child.recycle(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    /** The topmost application window's root, skipping overlays (the bubble,
     *  the face, the keyboard) so context reads the app the person is in. */
    private static AccessibilityNodeInfo topApplicationRoot(
            JawnAccessibilityService svc, JSONObject cfg) {
        try {
            List<AccessibilityWindowInfo> wins = svc.getWindows();
            if (wins != null && !wins.isEmpty()) {
                List<AccessibilityWindowInfo> sorted = new ArrayList<>(wins);
                Collections.sort(sorted, new Comparator<AccessibilityWindowInfo>() {
                    @Override public int compare(AccessibilityWindowInfo a,
                            AccessibilityWindowInfo b) {
                        int la = 0, lb = 0;
                        try { la = a.getLayer(); } catch (Throwable ignored) {}
                        try { lb = b.getLayer(); } catch (Throwable ignored) {}
                        return Integer.compare(lb, la);
                    }
                });
                for (AccessibilityWindowInfo w : sorted) {
                    if (w == null) continue;
                    int type = 0;
                    try { type = w.getType(); } catch (Throwable ignored) {}
                    if (type != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo r = null;
                    try { r = w.getRoot(); } catch (Throwable ignored) {}
                    if (r == null) continue;
                    String pkg = str(r.getPackageName());
                    if (pkg.isEmpty() || isBlockedPackage(cfg, pkg)) {
                        try { r.recycle(); } catch (Throwable ignored) {}
                        continue;
                    }
                    return r;
                }
            }
        } catch (Throwable ignored) {}
        try { return svc.getRootInActiveWindow(); }
        catch (Throwable ignored) { return null; }
    }

    /**
     * Text in nodes whose screen bounds intersect the given raw screen box,
     * widened by the look margin so a word at the edge is not cut off. The
     * windows are walked top-down for the first application window with text:
     * the circle Activity or companion overlay may be the active window, but
     * the words belong to the app beneath it.
     * Returns "" when the service is disconnected, config disabled/paused,
     * the package is blocked, the tree is unavailable, or nothing survives
     * redaction (so callers fall back to their screenshot path).
     * Never logs text; respects redact_fields for password/editable nodes.
     */
    public static String regionText(Context context, float minX, float minY,
            float maxX, float maxY) {
        if (context == null) return "";
        try {
            JawnAccessibilityService svc = instance;
            if (svc == null || !svc.connected) return "";
            JSONObject cfg = getConfig(context);
            if (!cfg.optBoolean("enabled", true)) return "";
            if (cfg.optBoolean("paused", false)) return "";
            boolean redactFields = cfg.optBoolean("redact_fields", true);
            float density = 1f;
            try { density = context.getResources().getDisplayMetrics().density; }
            catch (Throwable ignored) {}
            float[] box = JawnThejawn.padBox(minX, minY, maxX, maxY,
                JawnThejawn.circlePadPx(density));
            float x1 = box[0], y1 = box[1], x2 = box[2], y2 = box[3];
            LinkedHashSet<String> lines = new LinkedHashSet<>();
            boolean found = false;
            try {
                List<AccessibilityWindowInfo> wins = svc.getWindows();
                if (wins != null && !wins.isEmpty()) {
                    List<AccessibilityWindowInfo> sorted = new ArrayList<>(wins);
                    Collections.sort(sorted, new Comparator<AccessibilityWindowInfo>() {
                        @Override public int compare(AccessibilityWindowInfo a,
                                AccessibilityWindowInfo b) {
                            int la = 0, lb = 0;
                            try { la = a.getLayer(); } catch (Throwable ignored) {}
                            try { lb = b.getLayer(); } catch (Throwable ignored) {}
                            return Integer.compare(lb, la);
                        }
                    });
                    for (AccessibilityWindowInfo w : sorted) {
                        if (w == null || found) continue;
                        int type = 0;
                        try { type = w.getType(); } catch (Throwable ignored) {}
                        if (type != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        AccessibilityNodeInfo r = null;
                        try { r = w.getRoot(); } catch (Throwable ignored) {}
                        if (r == null) continue;
                        try {
                            String rootPkg = str(r.getPackageName());
                            if (rootPkg.isEmpty() || isBlockedPackage(cfg, rootPkg)) continue;
                            collectRegionText(r, 0, x1, y1, x2, y2, redactFields,
                                lines, new int[]{0});
                            if (!lines.isEmpty()) found = true;
                        } finally {
                            try { r.recycle(); } catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (!found) {
                AccessibilityNodeInfo root = null;
                try {
                    root = svc.getRootInActiveWindow();
                    if (root != null) {
                        String rootPkg = str(root.getPackageName());
                        if (!rootPkg.isEmpty() && !isBlockedPackage(cfg, rootPkg)) {
                            collectRegionText(root, 0, x1, y1, x2, y2, redactFields,
                                lines, new int[]{0});
                        }
                    }
                } finally {
                    if (root != null) {
                        try { root.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
            if (lines.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                if (line == null || line.isEmpty()) continue;
                if (sb.length() >= REGION_TEXT_CAP) break;
                int sep = sb.length() > 0 ? 1 : 0;
                int room = REGION_TEXT_CAP - sb.length() - sep;
                if (room <= 0) break;
                if (sep == 1) sb.append('\n');
                if (line.length() > room) {
                    sb.append(line, 0, room);
                    break;
                }
                sb.append(line);
            }
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void collectRegionText(AccessibilityNodeInfo node, int depth,
            float minX, float minY, float maxX, float maxY, boolean redactFields,
            LinkedHashSet<String> lines, int[] visited) {
        if (node == null || depth > MAX_DEPTH) return;
        if (visited[0] >= 8000) return;
        visited[0]++;
        try {
            if (node.isPassword()) return;
            Rect rect = new Rect();
            boolean haveRect = false;
            try {
                node.getBoundsInScreen(rect);
                haveRect = true;
            } catch (Throwable ignored) {}
            boolean intersects = haveRect
                && rect.right > minX && rect.left < maxX
                && rect.bottom > minY && rect.top < maxY;
            if (intersects) {
                boolean editable = false;
                try { editable = node.isEditable(); } catch (Throwable ignored) {}
                boolean redacted = redactFields && editable;
                if (!redacted) {
                    String text = str(node.getText());
                    String desc = str(node.getContentDescription());
                    if (!text.isEmpty()) lines.add(text);
                    if (!desc.isEmpty()) lines.add(desc);
                }
            }
        } catch (Throwable ignored) {}
        int count = 0;
        try { count = node.getChildCount(); } catch (Throwable ignored) {}
        for (int i = 0; i < count; i++) {
            if (visited[0] >= 8000) return;
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    collectRegionText(child, depth + 1, minX, minY, maxX, maxY,
                        redactFields, lines, visited);
                }
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    // --- config normalization ------------------------------------------------

    private static JSONObject normalizeConfig(JSONObject raw) {
        JSONObject out = new JSONObject();
        if (raw == null) raw = new JSONObject();
        try {
            out.put("enabled", boolValue(raw, "enabled", true));
            out.put("paused", boolValue(raw, "paused", false));
            out.put("capture_text", boolValue(raw, "capture_text", true));
            out.put("screenshot_fallback", boolValue(raw, "screenshot_fallback", false));
            out.put("redact_fields", boolValue(raw, "redact_fields", true));
            out.put("debounce_ms", clamp(intValue(raw, "debounce_ms", DEFAULT_DEBOUNCE_MS),
                MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS));
            out.put("max_nodes", clamp(intValue(raw, "max_nodes", DEFAULT_MAX_NODES),
                MIN_MAX_NODES, MAX_MAX_NODES));
            out.put("keep_snapshots", clamp(intValue(raw, "keep_snapshots", DEFAULT_KEEP_SNAPSHOTS),
                1, MAX_KEEP_SNAPSHOTS));
            out.put("retention_minutes", clamp(intValue(raw, "retention_minutes", 0),
                0, MAX_RETENTION_MINUTES));
            out.put("audit_keep", clamp(intValue(raw, "audit_keep", DEFAULT_AUDIT_KEEP),
                MIN_AUDIT_KEEP, MAX_AUDIT_KEEP));

            LinkedHashSet<String> blocked = new LinkedHashSet<>();
            JSONArray rawBlocked = null;
            Object rawBlockedValue = raw.opt("blocked_packages");
            if (rawBlockedValue instanceof JSONArray) {
                rawBlocked = (JSONArray) rawBlockedValue;
            } else if (rawBlockedValue instanceof String) {
                String s = ((String) rawBlockedValue).trim();
                if (s.startsWith("[")) {
                    try { rawBlocked = new JSONArray(s); } catch (Throwable ignored) {}
                }
            }
            if (rawBlocked != null) {
                for (int i = 0; i < rawBlocked.length(); i++) {
                    if (blocked.size() >= MAX_BLOCKED_PACKAGES) break;
                    Object v = rawBlocked.opt(i);
                    if (!(v instanceof String)) continue;
                    String pkg = ((String) v).trim();
                    if (pkg.isEmpty()) continue;
                    if (pkg.length() > MAX_PACKAGE_LEN) pkg = pkg.substring(0, MAX_PACKAGE_LEN);
                    blocked.add(pkg);
                }
            }
            JSONArray blockedOut = new JSONArray();
            for (String pkg : blocked) blockedOut.put(pkg);
            out.put("blocked_packages", blockedOut);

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

    private static boolean isBlockedPackage(JSONObject cfg, String pkg) {
        if (cfg == null || pkg == null) return false;
        String p = pkg.trim();
        if (p.isEmpty()) return false;
        try {
            JSONArray arr = cfg.optJSONArray("blocked_packages");
            if (arr == null) return false;
            for (int i = 0; i < arr.length(); i++) {
                Object v = arr.opt(i);
                if (v instanceof String && p.equals(((String) v).trim())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static JSONArray readSnapshotsLocked(Context context) {
        JSONObject cfg = getConfig(context);
        int retention = cfg.optInt("retention_minutes", 0);
        return readSnapshotsLocked(context, retention, System.currentTimeMillis());
    }

    /**
     * Read stored snapshots, dropping blocked packages and (when
     * retentionMinutes > 0) anything older than that from now. Pruned results
     * are written back.
     */
    private static JSONArray readSnapshotsLocked(Context context, int retentionMinutes,
            long now) {
        JSONArray kept = new JSONArray();
        String raw = null;
        try {
            raw = prefs(context).getString(KEY_SNAPSHOTS, null);
            if (raw == null) return kept;
            JSONArray arr = new JSONArray(raw);
            JSONObject cfg = getConfig(context);
            long cutoff = retentionMinutes > 0
                ? now - (long) retentionMinutes * 60000L : Long.MIN_VALUE;
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) { changed = true; continue; }
                String pkg = item.optString("package", "");
                if (isBlockedPackage(cfg, pkg)) { changed = true; continue; }
                if (retentionMinutes > 0 && item.optLong("at", 0) < cutoff) {
                    changed = true;
                    continue;
                }
                kept.put(item);
            }
            if (changed) {
                prefs(context).edit().putString(KEY_SNAPSHOTS, kept.toString()).apply();
            }
        } catch (Throwable ignored) {
            return kept;
        }
        return kept;
    }

    private static JSONArray readAuditLocked(Context context) {
        try {
            String raw = prefs(context).getString(KEY_AUDIT, null);
            if (raw != null) return new JSONArray(raw);
        } catch (Throwable ignored) {}
        return new JSONArray();
    }

    /** Metadata-only audit entry: {at, package, mode, ok, error}, never screen text. */
    private static void recordAudit(Context context, String pkg, String mode, boolean ok,
            String error) {
        if (context == null) return;
        synchronized (LOCK) {
            try {
                int keep = clamp(getConfig(context).optInt("audit_keep", DEFAULT_AUDIT_KEEP),
                    MIN_AUDIT_KEEP, MAX_AUDIT_KEEP);
                JSONArray arr = readAuditLocked(context);
                JSONObject item = new JSONObject();
                item.put("at", System.currentTimeMillis());
                item.put("package", pkg == null ? "" : pkg);
                item.put("mode", mode == null ? "" : mode);
                item.put("ok", ok);
                String e = error == null ? "" : error;
                if (e.length() > 300) e = e.substring(0, 300);
                item.put("error", e);
                arr.put(item);
                if (arr.length() > keep) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - keep; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs(context).edit().putString(KEY_AUDIT, arr.toString()).apply();
            } catch (Throwable ignored) {}
        }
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
        String selection = "";
        int lineCount = 0;
        JSONArray nodes = new JSONArray();
    }

    private static CaptureResult captureRoot(AccessibilityNodeInfo root, boolean includeText,
            boolean redactFields, int maxNodes) throws Exception {
        CaptureResult result = new CaptureResult();
        result.packageName = str(root.getPackageName());
        try {
            AccessibilityWindowInfo window = root.getWindow();
            if (window != null) result.windowTitle = str(window.getTitle());
        } catch (Throwable ignored) {}
        JSONArray nodes = new JSONArray();
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        int[] visited = {0};
        String[] selection = {""};
        walkNode(root, 0, maxNodes, includeText, redactFields,
            nodes, lines, visited, selection);
        String[] built = buildText(lines, TEXT_CAP);
        result.text = built[0];
        try { result.lineCount = Integer.parseInt(built[1]); }
        catch (Throwable ignored) { result.lineCount = 0; }
        result.nodes = nodes;
        result.selection = selection[0];
        return result;
    }

    private static void walkNode(AccessibilityNodeInfo node, int depth, int maxNodes,
            boolean includeText, boolean redactFields, JSONArray nodes,
            LinkedHashSet<String> lines, int[] visited, String[] selection) throws Exception {
        if (node == null || depth > MAX_DEPTH) return;
        if (nodes.length() >= maxNodes) return;
        if (visited[0] >= Math.min(8000, maxNodes * 8)) return;
        visited[0]++;
        boolean password = node.isPassword();
        if (password) return;

        boolean editable = node.isEditable();
        boolean redacted = redactFields && (password || editable);
        String text = (includeText && !redacted) ? str(node.getText()) : "";
        if (selection[0].isEmpty() && includeText && !password) {
            String picked = selectedText(node, !redacted);
            if (!picked.isEmpty()) {
                selection[0] = picked.length() > 4000 ? picked.substring(0, 4000) : picked;
            }
        }
        String desc = (includeText && !redacted) ? str(node.getContentDescription()) : "";
        String viewId = str(node.getViewIdResourceName());
        String cls = str(node.getClassName());
        boolean clickable = node.isClickable();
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
                    redactFields, nodes, lines, visited, selection);
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static String selectedText(AccessibilityNodeInfo node, boolean allowSelectedView) {
        try {
            String text = str(node.getText());
            if (text.isEmpty()) return "";
            if (Build.VERSION.SDK_INT >= 28) {
                int start = node.getTextSelectionStart();
                int end = node.getTextSelectionEnd();
                if (start >= 0 && end > start && end <= text.length()) {
                    return text.substring(start, end).trim();
                }
            }
            if (allowSelectedView && node.isSelected()) return text.trim();
        } catch (Throwable ignored) { }
        return "";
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

    /** A full-screen frame through the accessibility service (API 30+), or
     *  null when the service is off or the capture is refused. Caller owns the
     *  returned software bitmap. */
    public static Bitmap takeAccessibilityScreenshot(Context context) {
        JawnAccessibilityService svc = instance;
        if (svc == null || !svc.connected) return null;
        if (Build.VERSION.SDK_INT < 30) return null;
        try {
            return captureScreenshotBitmap(svc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap captureScreenshotBitmap(final JawnAccessibilityService svc) throws Exception {
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("screenshot_requires_android_11");
        final CountDownLatch latch = new CountDownLatch(1);
        final Bitmap[] shot = new Bitmap[1];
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
                            shot[0] = soft;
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
            if (shot[0] == null) {
                throw new IllegalStateException(error[0] != null ? error[0] : "screenshot_failed");
            }
            return shot[0];
        } finally {
            try { executor.shutdownNow(); } catch (Throwable ignored) {}
        }
    }

    private static String takeScreenshotB64(final JawnAccessibilityService svc) throws Exception {
        Bitmap soft = captureScreenshotBitmap(svc);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!soft.compress(Bitmap.CompressFormat.JPEG, 80, out)) {
                throw new IllegalStateException("screenshot_compress_failed");
            }
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } finally {
            try { soft.recycle(); } catch (Throwable ignored) {}
        }
    }
}
