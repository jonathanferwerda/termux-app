package com.jawnos.app;

import android.app.Activity;
import android.webkit.JavascriptInterface;

import java.util.Locale;

/**
 * Opens a peer's Manager in the app's own full-screen WebView.
 *
 * <p>The manager is one web app; a peer is another house on the same wire. The
 * Android app already owns a full-screen manager surface
 * ({@link JawnWebViewActivity}); a remote workspace must open there rather than
 * being handed to the system browser by the single-app window's off-house URL
 * rule. The peer's ticket signs the new view in, and Android's Back finishes the
 * activity and returns to the house it was opened from.
 */
public class JawnRemoteBridge {

    private final Activity activity;

    public JawnRemoteBridge(Activity activity) {
        this.activity = activity;
    }

    @JavascriptInterface
    public void open(String url) {
        final String target = normalize(url);
        if (target.isEmpty()) return;
        activity.runOnUiThread(() -> {
            try {
                // A peer's Manager is a different host than the house, so it
                // needs the one-time token only in-app code can mint. This
                // bridge lives on a house page, so the URL is house-chosen.
                JawnWebViewActivity.launchTrusted(activity, target);
            } catch (Throwable ignored) {
                // no activity to take it; the page keeps its current view
            }
        });
    }

    /** Only a web address may be opened this way; another scheme is dropped. */
    private static String normalize(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) s = "https://" + s;
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return s;
        }
        return "";
    }
}
