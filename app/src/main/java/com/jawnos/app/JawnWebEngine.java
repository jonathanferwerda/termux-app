package com.jawnos.app;

import android.view.Surface;

import com.jawnos.shared.jawnos.JawnConstants;

/**
 * The JNI facade for libjawn_web_android.so, the Rust web engine's Android
 * host (A8). The JNI symbols live in the existing libjawnaudio.so shim
 * (app/src/main/cpp/JawnWebAndroidJni.cpp), which dlopen()s
 * libjawn_web_android.so beside libjawn_ui.so.
 *
 * A build without the engine answers 0 and an error() string instead of
 * throwing. The core surface is the SurfaceView page host, touch and IME; the
 * parity surface (notifications, runtime permissions, the file chooser,
 * downloads, the accessibility tree, Back and display metrics) arrived later
 * and each call answers 0 when the loaded library predates it.
 */
public final class JawnWebEngine {

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    static {
        boolean loaded = false;
        String error = "";
        try {
            System.loadLibrary("jawnaudio");
            nativeSetLibraryDir(JawnConstants.TERMUX_LIB_PREFIX_DIR_PATH);
            loaded = true;
        } catch (UnsatisfiedLinkError e) {
            error = e.getMessage() == null ? "the web engine shim is missing" : e.getMessage();
        }
        LOADED = loaded;
        LOAD_ERROR = error;
    }

    private JawnWebEngine() { }

    public static boolean isLoaded() { return LOADED; }

    public static String error() {
        if (!LOADED) return LOAD_ERROR;
        try {
            String value = nativeError();
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "the web engine question failed: " + t;
        }
    }

    // --- core SurfaceView page host -------------------------------------------

    public static int attach(Surface surface, int width, int height) {
        if (!LOADED || surface == null || width <= 0 || height <= 0) return 0;
        try { return nativeAttach(surface, width, height); } catch (Throwable t) { return 0; }
    }

    public static int detach() {
        if (!LOADED) return 0;
        try { return nativeDetach(); } catch (Throwable t) { return 0; }
    }

    public static int resize(int width, int height) {
        if (!LOADED || width <= 0 || height <= 0) return 0;
        try { return nativeResize(width, height); } catch (Throwable t) { return 0; }
    }

    public static int loadHtml(String html, String origin, boolean firstParty) {
        if (!LOADED || html == null) return 0;
        try {
            return nativeLoadHtml(html, origin == null ? "" : origin, firstParty);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int present() {
        if (!LOADED) return 0;
        try { return nativePresent(); } catch (Throwable t) { return 0; }
    }

    public static int touch(int pointerId, int x, int y, int actionMasked) {
        if (!LOADED) return 0;
        try { return nativeTouch(pointerId, x, y, actionMasked); } catch (Throwable t) { return 0; }
    }

    public static int imeBegin() {
        if (!LOADED) return 0;
        try { return nativeImeBegin(); } catch (Throwable t) { return 0; }
    }

    public static int imeUpdate(String text) {
        if (!LOADED) return 0;
        try { return nativeImeUpdate(text == null ? "" : text); } catch (Throwable t) { return 0; }
    }

    public static int imeCommit(String text) {
        if (!LOADED) return 0;
        try { return nativeImeCommit(text == null ? "" : text); } catch (Throwable t) { return 0; }
    }

    public static int imeCancel() {
        if (!LOADED) return 0;
        try { return nativeImeCancel(); } catch (Throwable t) { return 0; }
    }

    public static int imeDelete(int before, int after) {
        if (!LOADED) return 0;
        try { return nativeImeDelete(before, after); } catch (Throwable t) { return 0; }
    }

    public static int imeSelection(int start, int end) {
        if (!LOADED) return 0;
        try { return nativeImeSelection(start, end); } catch (Throwable t) { return 0; }
    }

    public static int imeKey(String key) {
        if (!LOADED) return 0;
        try { return nativeImeKey(key == null ? "" : key); } catch (Throwable t) { return 0; }
    }

    // Lifecycle codes: 0 pause, 1 resume, 2 stop, 3 destroy,
    // 4 background-audio off, 5 background-audio on.
    public static int lifecycle(int event) {
        if (!LOADED) return 0;
        try { return nativeLifecycle(event); } catch (Throwable t) { return 0; }
    }

    // --- A8.2 content-process host ---------------------------------------------

    /** True when the loaded engine exports the A8.2 content-process symbols. */
    public static boolean contentAvailable() {
        if (!LOADED) return false;
        try { return nativeContentAvailable() == 1; } catch (Throwable t) { return false; }
    }

    /** Stash the SurfaceView for the next content load; the guest gets it there. */
    public static int contentAttach(Surface surface, int width, int height) {
        if (!LOADED || surface == null || width <= 0 || height <= 0) return 0;
        try { return nativeContentAttach(surface, width, height); } catch (Throwable t) { return 0; }
    }

    /** Spawn the content-process guest `program` for the page at `url` (the URL's
     *  origin keys the sandbox) and load `html`. Returns 1 when the guest opened. */
    public static int contentLoad(String program, String url, String html, boolean firstParty) {
        if (!LOADED || program == null || program.isEmpty() || url == null || html == null) return 0;
        try {
            return nativeContentLoad(program, url, html, firstParty);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int contentResize(int width, int height) {
        if (!LOADED || width <= 0 || height <= 0) return 0;
        try { return nativeContentResize(width, height); } catch (Throwable t) { return 0; }
    }

    /** Present the guest's captured frame: 1 presented, 0 idle, -1 error. */
    public static int contentPresent() {
        if (!LOADED) return 0;
        try { return nativeContentPresent(); } catch (Throwable t) { return 0; }
    }

    public static int contentInput(String kind, String detail) {
        if (!LOADED || kind == null) return 0;
        try {
            return nativeContentInput(kind, detail == null ? "" : detail);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Run due timers/async work in the guest: 1 changed, 0 idle, -1 error. */
    public static int contentPump() {
        if (!LOADED) return 0;
        try { return nativeContentPump(); } catch (Throwable t) { return 0; }
    }

    /** Poll the guest: 0 healthy, 1 crashed (error() names it), 2 restarted. */
    public static int contentStep(long nowMs) {
        if (!LOADED) return 0;
        try { return nativeContentStep(nowMs); } catch (Throwable t) { return 0; }
    }

    public static int contentDetach() {
        if (!LOADED) return 0;
        try { return nativeContentDetach(); } catch (Throwable t) { return 0; }
    }

    /** The content host's facts as JSON (frames, restarts, crash, processId). */
    public static String contentJson() {
        if (!LOADED) return "null";
        try {
            String value = nativeContentJson();
            return value == null ? "null" : value;
        } catch (Throwable t) {
            return "null";
        }
    }

    // --- A8 parity surface ----------------------------------------------------

    /** Install the host whose call(class, method, args) forwards a validated
     *  jawnos.android.call to the app's existing bridge classes. Returns 1 when
     *  installed. */
    public static int setBridge(BridgeHost host) {
        if (!LOADED || host == null) return 0;
        try { return nativeSetBridge(host); } catch (Throwable t) { return 0; }
    }

    /** Install the host that posts one notice through JawnNotifyReceiver's
     *  contract. Returns 1 when installed. */
    public static int setNotify(NotifyHost host) {
        if (!LOADED || host == null) return 0;
        try { return nativeSetNotify(host); } catch (Throwable t) { return 0; }
    }

    /** Ask the engine permission broker: 0 allow, 1 deny, 2 prompt. */
    public static int permissionRequest(String permission, boolean userGesture) {
        if (!LOADED || permission == null) return 1;
        try {
            return nativePermissionRequest(permission, userGesture);
        } catch (Throwable t) {
            return 1;
        }
    }

    /** The platform request code for the pending ask on permission, or 0 when
     *  no platform grant is needed. */
    public static int permissionAsk(String permission) {
        if (!LOADED || permission == null) return 0;
        try { return nativePermissionAsk(permission); } catch (Throwable t) { return 0; }
    }

    /** Answer a pending engine prompt from onRequestPermissionsResult. */
    public static int permissionResult(int requestCode, boolean granted) {
        if (!LOADED) return 0;
        try { return nativePermissionResult(requestCode, granted); } catch (Throwable t) { return 0; }
    }

    /** Open the file chooser for the DOM node with id elementId. */
    public static int fileChooserOpen(int elementId) {
        if (!LOADED) return 0;
        try { return nativeFileChooserOpen(elementId); } catch (Throwable t) { return 0; }
    }

    /** Feed the picker's result: the picked display names joined with the
     *  ASCII unit separator (0x1f). */
    public static int fileChooserResult(String names) {
        if (!LOADED) return -1;
        try {
            return nativeFileChooserResult(names == null ? "" : names);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** The Android accessibility tree as a JSON array. */
    public static String accessibilityJson() {
        if (!LOADED) return "[]";
        try {
            String value = nativeAccessibilityJson();
            return value == null ? "[]" : value;
        } catch (Throwable t) {
            return "[]";
        }
    }

    /** Perform one Android accessibility action: 1 handled, 0 refused. */
    public static int accessibilityAction(int nodeId, int action, String text) {
        if (!LOADED) return 0;
        try {
            return nativeAccessibilityAction(nodeId, action, text == null ? "" : text);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Apply one hardware Back press: 0 exit, 1 hid the keyboard, 2 the page
     *  consumed it, 3 history went back. */
    public static int back(boolean keyboardShown) {
        if (!LOADED) return 0;
        try { return nativeBack(keyboardShown); } catch (Throwable t) { return 0; }
    }

    /** Adopt the Android display facts (physical size, density in 1/10000,
     *  Surface rotation, window insets). */
    public static int setDisplay(int widthPx, int heightPx, int densityE4, int rotation,
                                 int insetTop, int insetRight, int insetBottom, int insetLeft) {
        if (!LOADED) return 0;
        try {
            return nativeSetDisplay(widthPx, heightPx, densityE4, rotation,
                insetTop, insetRight, insetBottom, insetLeft);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** The host the engine's validated jawnos.android.call crosses. */
    public interface BridgeHost {
        String call(String javaClass, String method, String argsJoinedByUnitSeparator);
    }

    /** The host the engine's notifications cross. */
    public interface NotifyHost {
        boolean post(String title, String body, String app, String tag, int flags, String url);
    }

    private static native void nativeSetLibraryDir(String dir);
    private static native int nativeAttach(Surface surface, int width, int height);
    private static native int nativeDetach();
    private static native int nativeResize(int width, int height);
    private static native int nativeLoadHtml(String html, String origin, boolean firstParty);
    private static native int nativePresent();
    private static native int nativeTouch(int pointerId, int x, int y, int actionMasked);
    private static native int nativeImeBegin();
    private static native int nativeImeUpdate(String text);
    private static native int nativeImeCommit(String text);
    private static native int nativeImeCancel();
    private static native int nativeImeDelete(int before, int after);
    private static native int nativeImeSelection(int start, int end);
    private static native int nativeImeKey(String key);
    private static native int nativeLifecycle(int event);
    private static native int nativeSetBridge(BridgeHost host);
    private static native int nativeSetNotify(NotifyHost host);
    private static native int nativePermissionRequest(String permission, boolean userGesture);
    private static native int nativePermissionAsk(String permission);
    private static native int nativePermissionResult(int requestCode, boolean granted);
    private static native int nativeFileChooserOpen(int elementId);
    private static native int nativeFileChooserResult(String names);
    private static native String nativeAccessibilityJson();
    private static native int nativeAccessibilityAction(int nodeId, int action, String text);
    private static native int nativeBack(boolean keyboardShown);
    private static native int nativeSetDisplay(int widthPx, int heightPx, int densityE4, int rotation,
                                               int insetTop, int insetRight, int insetBottom, int insetLeft);
    private static native int nativeContentAvailable();
    private static native int nativeContentAttach(Surface surface, int width, int height);
    private static native int nativeContentLoad(String program, String url, String html, boolean firstParty);
    private static native int nativeContentResize(int width, int height);
    private static native int nativeContentPresent();
    private static native int nativeContentInput(String kind, String detail);
    private static native int nativeContentPump();
    private static native int nativeContentStep(long nowMs);
    private static native int nativeContentDetach();
    private static native String nativeContentJson();
    private static native String nativeError();
}
