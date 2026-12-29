package com.jawnos.app;

/**
 * The web-engine choice for the JawnOS UI, kept free of Android types so a
 * plain JVM can test it (JawnWebEnginePrefTest).
 *
 * The person picks the engine in the dashboard's Open card. The stored value
 * is technical and never changes with the display name: {@code webview} is
 * the app's own Android WebView (the default, and what every unknown or
 * absent value falls back to, so a fresh install or a stale pref can never
 * land on the pilot engine), and {@code jawn-web} is the own Rust engine in
 * {@link JawnNativeWebActivity}. The labels live here alone, so renaming the
 * engine's display name is a one-line change.
 */
public final class JawnWebEnginePref {

    /** Stored value for the Android WebView engine (the default). */
    public static final String WEBVIEW = "webview";
    /** Stored value for the own jawn-web engine. */
    public static final String NATIVE = "jawn-web";
    /** What an absent or unrecognised pref means: the WebView. */
    public static final String DEFAULT = WEBVIEW;

    private static final String[] VALUES = { WEBVIEW, NATIVE };
    private static final String[] LABELS = { "WebView/Chrome", "Jawnternet" };

    private JawnWebEnginePref() {
    }

    /** The stored value for anything read from the prefs: the native engine
     *  only when it was asked for by name, the WebView for everything else. */
    public static String normalize(String value) {
        if (value == null) return DEFAULT;
        String v = value.trim().toLowerCase(java.util.Locale.US);
        if (v.equals(NATIVE) || v.equals("native") || v.equals("jawn_web") || v.equals("jawnternet")) return NATIVE;
        return WEBVIEW;
    }

    /** Whether this (possibly raw) pref value chooses the own engine. */
    public static boolean isNative(String value) {
        return NATIVE.equals(normalize(value));
    }

    /** How many choices the selector offers; index i pairs LABELS[i] with VALUES[i]. */
    public static int count() {
        return VALUES.length;
    }

    /** The stored value at a selector position, clamped to the offered range. */
    public static String valueAt(int index) {
        if (index < 0) index = 0;
        if (index >= VALUES.length) index = VALUES.length - 1;
        return VALUES[index];
    }

    /** The display label at a selector position, clamped to the offered range. */
    public static String labelAt(int index) {
        if (index < 0) index = 0;
        if (index >= LABELS.length) index = LABELS.length - 1;
        return LABELS[index];
    }

    /** The selector position for a (possibly raw) pref value. */
    public static int indexFor(String value) {
        return isNative(value) ? 1 : 0;
    }

    /** The display label for a (possibly raw) pref value. */
    public static String labelFor(String value) {
        return labelAt(indexFor(value));
    }

    /**
     * Whether a bare launch of the WebView activity should be handed to the
     * native engine instead. Only a bare launch forwards: an intent carrying
     * a URL (a notification tap, a deep link, a remote workspace) stays in
     * the WebView, because the native host always loads the Manager root and
     * would drop the destination. A trusted launch carries a one-time token
     * and never forwards either (the caller folds any other special extra,
     * such as show-when-locked, into that flag). And nothing forwards before
     * the house is installed, so first-run provisioning still runs in the
     * WebView.
     */
    public static boolean shouldForwardToNative(String value, boolean hasUrlExtra,
                                                boolean hasTrustedExtra, boolean installed) {
        return isNative(value) && installed && !hasUrlExtra && !hasTrustedExtra;
    }
}
