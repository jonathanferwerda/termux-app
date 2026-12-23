package com.jawnos.app;

import android.view.Surface;

import com.jawnos.shared.jawnos.JawnConstants;

/**
 * The JNI facade for libjawn_ui.so, the Rust engine's first native screen.
 * The JNI symbols live in the existing libjawnaudio.so shim
 * (app/src/main/cpp/JawnNativeUiJni.cpp), which dlopen()s libjawn_ui.so.
 * A build without the engine answers 0 and reports the reason via error().
 */
public final class JawnNativeUi {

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
            error = e.getMessage() == null ? "the native UI shim is missing" : e.getMessage();
        }
        LOADED = loaded;
        LOAD_ERROR = error;
    }

    private JawnNativeUi() { }

    public static boolean isLoaded() { return LOADED; }

    public static String error() {
        if (!LOADED) return LOAD_ERROR;
        try {
            String value = nativeError();
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "the native UI question failed: " + t;
        }
    }

    public static int attach(Surface surface, int width, int height) {
        if (!LOADED || surface == null || width <= 0 || height <= 0) return 0;
        try { return nativeAttach(surface, width, height); } catch (Throwable t) { return 0; }
    }

    public static int resize(int width, int height) {
        if (!LOADED || width <= 0 || height <= 0) return 0;
        try { return nativeResize(width, height); } catch (Throwable t) { return 0; }
    }

    public static int setState(String json) {
        if (!LOADED || json == null || json.isEmpty()) return 0;
        try { return nativeSetState(json); } catch (Throwable t) { return 0; }
    }

    public static int tick() {
        if (!LOADED) return 0;
        try { return nativeTick(); } catch (Throwable t) { return 0; }
    }

    public static int present() {
        if (!LOADED) return 0;
        try { return nativePresent(); } catch (Throwable t) { return 0; }
    }

    public static int pointer(int x, int y, int phase) {
        if (!LOADED) return 0;
        try { return nativePointer(x, y, phase); } catch (Throwable t) { return 0; }
    }

    public static int detach() {
        if (!LOADED) return 0;
        try { return nativeDetach(); } catch (Throwable t) { return 0; }
    }

    private static native void nativeSetLibraryDir(String dir);

    private static native int nativeAttach(Surface surface, int width, int height);
    private static native int nativeDetach();
    private static native int nativeResize(int width, int height);
    private static native int nativeSetState(String json);
    private static native int nativeTick();
    private static native int nativePresent();
    private static native int nativePointer(int x, int y, int phase);
    private static native String nativeError();
}
