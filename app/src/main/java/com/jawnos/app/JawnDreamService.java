package com.jawnos.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.dreams.DreamService;
import android.text.format.DateFormat;
import android.view.View;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.jawnos.R;

import org.json.JSONObject;

import java.util.Date;

/**
 * The dock face: a spare phone or tablet on a charger, in a stand, or in a
 * dock becomes the house's ambient display instead of a dark rectangle.
 *
 * The person selects this in Settings -> Display -> Screen saver; the system
 * binds it with BIND_DREAM_SERVICE. It is non-interactive (a touch wakes the
 * device, the platform's own dream behaviour), draws a large clock, the house
 * name and the widgets' own status line, and touches no network unless a
 * jawn_dream_url pref names a page. That page is the only network path, and
 * it is opt-in; a failed load falls back to the native view.
 *
 * The clock and status helpers are shared with {@link JawnDisplayActivity}, so
 * the dock face and the second-display surface read the same local state.
 */
public class JawnDreamService extends DreamService {

    /** The dream's own pref file; the URL is the only thing in it. */
    static final String PREFS = "jawn_dream";
    static final String KEY_URL = "jawn_dream_url";

    /**
     * The home-screen widgets' pref file and key (see the widgets change's
     * JawnWidgets). Read directly so this class compiles and works whether or
     * not that class is present; the value is the same one the widgets show.
     */
    static final String WIDGET_PREFS = "jawn_widgets";
    static final String KEY_STATUS = "jawn_widget_status";

    private static final long MINUTE_MS = 60L * 1000L;

    /** Whether a dream is actually on screen, for display.dream_status. */
    private static volatile boolean active;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView clock;
    private TextView date;
    private TextView status;
    private TextView footer;
    private FrameLayout root;
    private WebView web;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            ui.postDelayed(this, delayToNextMinute());
        }
    };

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        setFullscreen(true);
        setContentView(R.layout.jawn_dream);
        root = findViewById(R.id.jawn_dream_root);
        clock = findViewById(R.id.jawn_dream_clock);
        date = findViewById(R.id.jawn_dream_date);
        status = findViewById(R.id.jawn_dream_status);
        footer = findViewById(R.id.jawn_dream_footer);
        if (footer != null) footer.setText(R.string.jawn_dream_label);
        refresh();
        maybeAddWebView();
    }

    @Override
    public void onDreamingStarted() {
        super.onDreamingStarted();
        active = true;
        startTicker();
        refresh();
        if (web == null) maybeAddWebView();
    }

    @Override
    public void onDreamingStopped() {
        active = false;
        stopTicker();
        releaseWeb();
        super.onDreamingStopped();
    }

    @Override
    public void onDetachedFromWindow() {
        stopTicker();
        releaseWeb();
        super.onDetachedFromWindow();
    }

    @Override
    public void onDestroy() {
        stopTicker();
        releaseWeb();
        active = false;
        super.onDestroy();
    }

    // --- the ticker -------------------------------------------------------

    private void startTicker() {
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    private void stopTicker() {
        ui.removeCallbacks(tick);
    }

    private static long delayToNextMinute() {
        return MINUTE_MS - (System.currentTimeMillis() % MINUTE_MS) + 100L;
    }

    private void refresh() {
        long now = System.currentTimeMillis();
        if (clock != null) clock.setText(clockText(this, now));
        if (date != null) date.setText(dateText(now));
        if (status != null) {
            String line = widgetStatus(this);
            status.setText(line);
            status.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    // --- the optional page ------------------------------------------------

    private void maybeAddWebView() {
        if (web != null || root == null) return;
        final String url = dreamUrl(this);
        if (url.isEmpty()) return;
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            JawnLog.append("dream: ignoring non-http url");
            return;
        }
        try {
            WebView view = new WebView(this);
            view.setBackgroundColor(0xFF0B0D0C);
            WebSettings settings = view.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            view.setWebViewClient(new WebViewClient() {
                @Override
                public void onReceivedError(WebView failed, WebResourceRequest request,
                                            WebResourceError error) {
                    if (request != null && request.isForMainFrame()) {
                        // The native view is already underneath; drop the
                        // failed page and let the clock stand.
                        ui.post(new Runnable() {
                            @Override public void run() { releaseWeb(); }
                        });
                    }
                }
            });
            root.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
            web = view;
            view.loadUrl(url);
        } catch (Throwable t) {
            JawnLog.append("dream: web view failed: " + t);
            releaseWeb();
        }
    }

    private void releaseWeb() {
        WebView view = web;
        web = null;
        if (view == null) return;
        try {
            if (root != null) root.removeView(view);
        } catch (Throwable ignored) { }
        try { view.stopLoading(); } catch (Throwable ignored) { }
        try { view.destroy(); } catch (Throwable ignored) { }
    }

    static String dreamUrl(Context context) {
        if (context == null) return "";
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String url = prefs.getString(KEY_URL, "");
            return url == null ? "" : url.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** The widgets' last status line, or empty when nothing has written one. */
    static String widgetStatus(Context context) {
        if (context == null) return "";
        try {
            SharedPreferences prefs = context.getSharedPreferences(WIDGET_PREFS, Context.MODE_PRIVATE);
            String line = prefs.getString(KEY_STATUS, "");
            return line == null ? "" : line.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String clockText(Context context, long at) {
        String pattern;
        try {
            pattern = DateFormat.is24HourFormat(context) ? "HH:mm" : "h:mm";
        } catch (Throwable ignored) {
            pattern = "HH:mm";
        }
        return DateFormat.format(pattern, new Date(at)).toString();
    }

    static String dateText(long at) {
        return DateFormat.format("EEEE, MMMM d", new Date(at)).toString();
    }

    // --- display.dream_status ---------------------------------------------

    /**
     * Whether the dream is declared, chosen in Settings and enabled, plus the
     * settings that make a dock wake it. Local settings only; no binder call
     * into the system dream manager.
     */
    static JSONObject status(Context context) {
        JSONObject out = new JSONObject();
        try {
            ComponentName me = new ComponentName(context, JawnDreamService.class);
            out.put("service", me.flattenToShortString());
            out.put("available", declared(context));
            String components = secureString(context, "screensaver_components");
            out.put("components", components);
            out.put("selected", components.contains(me.flattenToString())
                || components.contains(me.flattenToShortString())
                || (components.contains(me.getPackageName())
                    && components.contains(me.getClassName())));
            out.put("enabled", secureFlag(context, "screensaver_enabled"));
            out.put("activate_on_dock", secureFlag(context, "screensaver_activate_on_dock"));
            out.put("activate_on_sleep", secureFlag(context, "screensaver_activate_on_sleep"));
            out.put("active", active);
            out.put("url_configured", !dreamUrl(context).isEmpty());
        } catch (Throwable t) {
            try { out.put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) { }
        }
        return out;
    }

    private static boolean declared(Context context) {
        try {
            Intent probe = new Intent(DreamService.SERVICE_INTERFACE).setPackage(context.getPackageName());
            ResolveInfo info = context.getPackageManager().resolveService(probe, 0);
            return info != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String secureString(Context context, String key) {
        try {
            String value = Settings.Secure.getString(context.getContentResolver(), key);
            return value == null ? "" : value;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean secureFlag(Context context, String key) {
        try {
            return Settings.Secure.getInt(context.getContentResolver(), key, 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
