package com.jawnos.app;

import android.Manifest;
import android.animation.ValueAnimator;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.animation.DecelerateInterpolator;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The floating Jawn: the phone's companion in a real Android overlay window.
 *
 * The manager page draws the same face inside its own WebView, and a face that
 * blinks 20 times a second invalidates the whole page renderer. This window is
 * the small transparent surface instead: the same persona/overlay page, the
 * same rig and wardrobe, with the manager page's companion stopped while it is
 * up. It is draggable, it remembers where it was left, and it steps off an
 * in-app window using the layout the hidden page companion reports (the same
 * rules the desktop widget uses).
 *
 * The window is TYPE_APPLICATION_OVERLAY and NOT_FOCUSABLE, so it takes a touch
 * only on the face and never steals the keyboard or Back. The app's foreground
 * session service (and the invisible status dot) keep the process alive; this
 * class only owns the view. {@link #show(Context)} is safe to call again.
 */
public final class JawnCompanionOverlay {

    private static final String TAG = "JawnCompanionOverlay";
    private static final String PREFS = "jawn_companion_overlay";

    private static final Handler ui = new Handler(Looper.getMainLooper());

    private static Context app;
    private static WindowManager window;
    private static WebView web;
    private static WindowManager.LayoutParams params;
    private static ScreenReceiver screenReceiver;
    private static WebView managerPage;
    private static int managerOriginX;
    private static int managerOriginY;
    private static long manualUntil;
    private static volatile String lastLayout;
    private static ValueAnimator moveAnimator;

    // The phone's own recogniser (the same bridge the keyboard uses). The
    // overlay is created from a Service, so it cannot raise the system
    // microphone dialog; a missing grant is reported in the bubble instead.
    private static JawnSpeech speech;
    private static JawnRecorder recorder;
    private static boolean voiceRequested;
    private static boolean voiceListening;
    private static boolean voiceFallback;
    private static Runnable voiceFallbackTimeout;
    // A person's own stop must not be reported as "I did not catch that": the
    // recogniser often answers stopListening() with a no-speech error.
    private static boolean voiceStopping;

    // The speech bubble is its own focusable overlay window: the face stays
    // NOT_FOCUSABLE so it never steals the keyboard, and only the bubble asks
    // for the caret. It sits at the top of the glass, clear of the IME.
    private static View bubble;
    private static LinearLayout bubbleRoot;
    private static ScrollView bubbleScroll;
    private static TextView bubbleReply;
    private static EditText bubbleInput;
    private static Button bubbleSend;
    private static Button bubbleMic;
    private static WindowManager.LayoutParams bubbleParams;
    private static final StringBuilder bubbleTranscript = new StringBuilder();
    private static String bubblePending = "";
    private static boolean bubbleBusy;
    private static long lastTapAt;
    private static Runnable tapPending;
    private static volatile boolean pendingConverse;

    // The face's long-press menu is the same shared spec the web and desktop
    // Jawns read; this is only a native renderer for it.
    private static View listeningRing;
    private static WindowManager.LayoutParams listeningParams;
    private static View contextMenu;
    private static WindowManager.LayoutParams contextMenuParams;
    private static boolean contextMenuListening;
    private static String contextMenuStatus = "active";
    private static String contextMenuSurface = "webui";
    private static final String FALLBACK_MENU =
        "{\"ok\":1,\"listening\":0,\"surface\":\"webui\",\"groups\":["
        + "{\"head\":\"Status\",\"items\":["
        + "{\"id\":\"status:active\",\"label\":\"Active\",\"kind\":\"radio\"},"
        + "{\"id\":\"status:calm\",\"label\":\"Calm\",\"kind\":\"radio\"},"
        + "{\"id\":\"status:idle\",\"label\":\"Idle\",\"kind\":\"radio\"}]},"
        + "{\"head\":\"Jawn\",\"items\":["
        + "{\"id\":\"surface:webui\",\"label\":\"WebUI Jawn\",\"kind\":\"radio\"},"
        + "{\"id\":\"surface:desktop\",\"label\":\"Desktop overlay\",\"kind\":\"radio\"}]},"
        + "{\"head\":\"Position\",\"items\":["
        + "{\"id\":\"position:pin\",\"label\":\"Set as number 1 position\",\"kind\":\"radio\"}]},"
        + "{\"head\":null,\"items\":["
        + "{\"id\":\"outfit:next\",\"label\":\"Change outfit\",\"kind\":\"item\"},"
        + "{\"id\":\"listen:toggle\",\"label\":\"Start listening\",\"kind\":\"item\"},"
        + "{\"id\":\"open:webui\",\"label\":\"Open WebUI\",\"kind\":\"item\"},"
        + "{\"id\":\"open:desktop\",\"label\":\"Open Desktop\",\"kind\":\"item\"},"
        + "{\"id\":\"quit:jawn\",\"label\":\"Quit the floating Jawn\",\"kind\":\"item\"}]}]}";

    private JawnCompanionOverlay() {}

    /** The manager page whose windows the overlay steps around. */
    public static void attachManager(WebView page) {
        managerPage = page;
        noteManagerGeometry();
    }

    /** Refresh the page's screen origin after a resize or a bar change. */
    public static void noteManagerGeometry() {
        WebView page = managerPage;
        if (page == null || !page.isAttachedToWindow()) { return; }
        try {
            int[] at = new int[2];
            page.getLocationOnScreen(at);
            managerOriginX = at[0];
            managerOriginY = at[1];
        } catch (Throwable ignored) {
            managerOriginX = 0;
            managerOriginY = 0;
        }
    }

    /** The manager page's live layout, pushed over its own bridge rather than
     *  polled from this window. The overlay page steps aside on the same beat. */
    public static void applyLayout(final String json) {
        if (json == null || json.isEmpty()) { return; }
        lastLayout = json;
        ui.post(new Runnable() {
            @Override public void run() {
                WebView page = web;
                if (page == null) { return; }
                noteManagerGeometry();
                applyStoredLayout(page);
            }
        });
    }

    private static void applyStoredLayout(WebView page) {
        String json = lastLayout;
        if (page == null || json == null || json.isEmpty()) { return; }
        try {
            page.evaluateJavascript(
                "window.thejawnOverlayAvoid&&window.thejawnOverlayAvoid(" + json + ");", null);
        } catch (Throwable ignored) { }
    }

    /** Create the floating face. The page decides whether the companion is on;
     *  with it off, this is a small blank WebView that polls the setting. */
    public static void show(final Context context) {
        final Context application = context.getApplicationContext();
        ui.post(new Runnable() {
            @Override public void run() {
                if (web != null) {
                    // A window created before the manager had its session can
                    // be sitting on the Gate; the later page load asks again.
                    String current = null;
                    try { current = web.getUrl(); } catch (Throwable ignored) { }
                    if (current == null || current.indexOf("/sound/wake/companion") < 0) {
                        try { web.loadUrl(overlayUrl(application)); } catch (Throwable ignored) { }
                    }
                    return;
                }
                try {
                    if (!Settings.canDrawOverlays(application)) {
                        JawnLog.append("companion overlay: overlay permission is not granted");
                        return;
                    }
                    app = application;
                    window = (WindowManager) application.getSystemService(Context.WINDOW_SERVICE);
                    if (window == null) { return; }
                    ensureSpeech();
                    ensureRecorder();

                    WebView view = new WebView(application);
                    view.setBackgroundColor(Color.TRANSPARENT);
                    // Invisible, not gone: the page has to keep its slow
                    // reading alive so a Health toggle can bring him back
                    // without an app restart.
                    view.setVisibility(View.VISIBLE);
                    view.setAlpha(0f);
                    view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                    WebSettings settings = view.getSettings();
                    settings.setJavaScriptEnabled(true);
                    settings.setDomStorageEnabled(true);
                    settings.setAllowFileAccess(false);
                    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
                    settings.setMediaPlaybackRequiresUserGesture(true);
                    view.addJavascriptInterface(new Bridge(), "JawnCompanion");
                    // The whisper.cpp fallback records the clip here and the
                    // page posts it to /manager/dictate, exactly as the
                    // keyboard's own recorder does.
                    if (recorder != null) { view.addJavascriptInterface(recorder, "JawnRecorder"); }
                    view.setWebViewClient(new WebViewClient() {
                        @Override public void onPageFinished(WebView page, String url) {
                            if (url == null || url.indexOf("/sound/wake/companion") < 0) { return; }
                            page.evaluateJavascript(
                                "(document.title||'').trim().toLowerCase()==='gate'?'gate':'ok'",
                                value -> {
                                    if (value != null && value.contains("gate")) {
                                        page.setAlpha(0f);
                                    }
                                });
                        }
                    });
                    view.setOnTouchListener(new Drag());

                    int density = Math.max(1, (int) application.getResources().getDisplayMetrics().density);
                    int width = dp(application, 56);
                    int height = dp(application, 67);
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        width, height,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.TOP | Gravity.START;
                    SharedPreferences prefs = prefs(application);
                    int[] whole = display(application);
                    int savedX = prefs.getInt("x", Integer.MIN_VALUE);
                    int savedY = prefs.getInt("y", Integer.MIN_VALUE);
                    lp.x = savedX == Integer.MIN_VALUE
                        ? Math.max(0, whole[0] - width - dp(application, 16)) : savedX;
                    lp.y = savedY == Integer.MIN_VALUE
                        ? Math.max(0, whole[1] - height - dp(application, 80)) : savedY;
                    manualUntil = prefs.getLong("manual_until", 0L);
                    clamp(lp, application);
                    params = lp;

                    window.addView(view, lp);
                    web = view;
                    startScreenReceiver(application);
                    view.loadUrl(overlayUrl(application));
                    JawnLog.append("companion overlay: shown");
                } catch (Throwable t) {
                    JawnLog.append("companion overlay: could not show: " + t);
                    hide(application);
                }
            }
        });
    }

    /** Remove the window; the session ended or the person stopped Jawn. */
    public static void hide(final Context context) {
        final Context application = context == null ? app : context.getApplicationContext();
        ui.post(new Runnable() {
            @Override public void run() {
                stopScreenReceiver();
                if (moveAnimator != null) {
                    try { moveAnimator.cancel(); } catch (Throwable ignored) { }
                    moveAnimator = null;
                }
                if (speech != null) {
                    try { speech.destroy(); } catch (Throwable ignored) { }
                    speech = null;
                }
                if (recorder != null) {
                    try { recorder.cancel(); } catch (Throwable ignored) { }
                    recorder = null;
                }
                cancelVoiceFallbackTimeout();
                voiceRequested = false;
                voiceListening = false;
                voiceFallback = false;
                hideListeningRing();
                hideBubble();
                if (web != null && window != null) {
                    try { window.removeView(web); } catch (Throwable ignored) { }
                }
                if (web != null) {
                    try { web.destroy(); } catch (Throwable ignored) { }
                }
                web = null;
                window = null;
                params = null;
                if (application != null) { app = application; }
            }
        });
    }

    /** Stop drawing the page's own companion: the overlay is the one Jawn. */
    public static void adopt(final WebView page) {
        if (page == null) { return; }
        page.post(new Runnable() {
            @Override public void run() {
                page.evaluateJavascript(
                    "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay(true);", null);
            }
        });
    }

    private static String overlayUrl(Context context) {
        int port = JawnLauncher.getJawnPort(context);
        return JawnLauncher.getManagerUrl(context, port) + "/sound/wake/companion";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /** The usable screen in pixels: window bounds less the system bars. */
    private static int[] screen(Context context) {
        int w = context.getResources().getDisplayMetrics().widthPixels;
        int h = context.getResources().getDisplayMetrics().heightPixels;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                android.graphics.Rect bounds = wm.getCurrentWindowMetrics().getBounds();
                android.graphics.Insets bars = wm.getCurrentWindowMetrics().getWindowInsets()
                    .getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout());
                w = Math.max(1, bounds.width() - bars.left - bars.right);
                h = Math.max(1, bounds.height() - bars.top - bars.bottom);
            } catch (Throwable ignored) { }
        }
        return new int[] { w, h };
    }

    /** The whole screen in pixels, bars included. The face is laid out in this
     *  space (FLAG_LAYOUT_IN_SCREEN), so a drag can reach every edge; content
     *  that must clear the status bar still uses {@link #topInset}. */
    private static int[] display(Context context) {
        int w = context.getResources().getDisplayMetrics().widthPixels;
        int h = context.getResources().getDisplayMetrics().heightPixels;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                android.graphics.Rect bounds = wm.getCurrentWindowMetrics().getBounds();
                w = Math.max(1, bounds.width());
                h = Math.max(1, bounds.height());
            } catch (Throwable ignored) { }
        }
        return new int[] { w, h };
    }

    /** Keep the face inside the whole display: unlike the bubble and the menu,
     *  it may sit over a system bar. */
    private static void clamp(WindowManager.LayoutParams lp, Context context) {
        int[] whole = display(context);
        lp.x = Math.max(0, Math.min(lp.x, whole[0] - lp.width));
        lp.y = Math.max(0, Math.min(lp.y, whole[1] - lp.height));
    }

    /** Keep a surface the person has to touch inside the usable area, so a
     *  system bar never covers one of its rows. */
    private static void clampUsable(WindowManager.LayoutParams lp, Context context) {
        int[] usable = screen(context);
        lp.x = Math.max(0, Math.min(lp.x, usable[0] - lp.width));
        lp.y = Math.max(0, Math.min(lp.y, usable[1] - lp.height));
    }

    private static void update() {
        if (web == null || window == null || params == null) { return; }
        try { window.updateViewLayout(web, params); } catch (Throwable ignored) { }
        positionListeningRing();
    }

    private static void remember(Context context, WindowManager.LayoutParams lp, long manual) {
        manualUntil = manual;
        prefs(context).edit()
            .putInt("x", lp.x)
            .putInt("y", lp.y)
            .putLong("manual_until", manualUntil)
            .apply();
    }

    // ---- the page's side ----

    /** window.JawnCompanion: geometry and commands from the overlay page. */
    private static final class Bridge {

        @JavascriptInterface
        public void ready(final int width, final int height) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (web == null || params == null || app == null) { return; }
                    params.width = Math.max(1, dp(app, width));
                    params.height = Math.max(1, dp(app, height));
                    clamp(params, app);
                    update();
                    web.setVisibility(View.VISIBLE);
                    web.setAlpha(1f);
                    // A freshly loaded page has no desk yet: replay the last
                    // layout the manager pushed so it starts in the right spot.
                    noteManagerGeometry();
                    applyStoredLayout(web);
                }
            });
        }

        @JavascriptInterface
        public void moveTo(final float x, final float y) {
            final int px = app == null ? 0 : dp(app, x);
            final int py = app == null ? 0 : dp(app, y);
            ui.post(new Runnable() {
                @Override public void run() {
                    if (web == null || params == null || app == null) { return; }
                    int targetX = px;
                    int targetY = py;
                    int[] whole = display(app);
                    targetX = Math.max(0, Math.min(targetX, whole[0] - params.width));
                    targetY = Math.max(0, Math.min(targetY, whole[1] - params.height));
                    web.setVisibility(View.VISIBLE);
                    web.setAlpha(1f);
                    if (targetX == params.x && targetY == params.y) { return; }
                    final int startX = params.x;
                    final int startY = params.y;
                    final int endX = targetX;
                    final int endY = targetY;
                    if (moveAnimator != null) {
                        try { moveAnimator.cancel(); } catch (Throwable ignored) { }
                    }
                    ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
                    animator.setDuration(240L);
                    animator.setInterpolator(new DecelerateInterpolator());
                    animator.addUpdateListener(a -> {
                        if (web == null || params == null) { return; }
                        float f = (float) a.getAnimatedValue();
                        params.x = Math.round(startX + (endX - startX) * f);
                        params.y = Math.round(startY + (endY - startY) * f);
                        update();
                    });
                    moveAnimator = animator;
                    animator.start();
                }
            });
        }

        @JavascriptInterface
        public String metrics() {
            try {
                JSONObject out = new JSONObject();
                if (params == null || app == null) { return out.toString(); }
                float density = Math.max(1f, app.getResources().getDisplayMetrics().density);
                int[] screen = screen(app);
                out.put("x", params.x / density);
                out.put("y", params.y / density);
                out.put("width", params.width / density);
                out.put("height", params.height / density);
                out.put("screenWidth", screen[0] / density);
                out.put("screenHeight", screen[1] / density);
                out.put("originX", managerOriginX / density);
                out.put("originY", managerOriginY / density);
                out.put("manual", System.currentTimeMillis() < manualUntil);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void listening(final boolean on) {
            ui.post(() -> showListeningRing(on));
        }

        /** The page's recorder owns the microphone while the phone's own
         *  recogniser is unavailable; this keeps the ring and the Stop label
         *  truthful and lets the second double tap stop the clip. */
        @JavascriptInterface
        public void fallback(final boolean on) {
            ui.post(() -> {
                if (on) {
                    cancelVoiceFallbackTimeout();
                    voiceFallback = true;
                    voiceRequested = true;
                    voiceListening = true;
                    showListeningRing(true);
                }
                else {
                    voiceFallback = false;
                    voiceRequested = false;
                    voiceListening = false;
                    hideListeningRing();
                }
                updateMicLabel();
            });
        }

        /** The local recorder's transcript, sent through the same Guide turn
         *  the recogniser's final phrase uses. */
        @JavascriptInterface
        public void heard(final String text) {
            ui.post(() -> onSpeechResult(text));
        }

        /** The local recorder could not start or the clip was unreadable. */
        @JavascriptInterface
        public void notice(final String message) {
            ui.post(() -> {
                cancelVoiceFallbackTimeout();
                voiceFallback = false;
                voiceRequested = false;
                voiceListening = false;
                hideListeningRing();
                updateMicLabel();
                voiceNotice((message == null || message.isEmpty())
                    ? "The local whisper engine could not transcribe that." : message);
            });
        }

        @JavascriptInterface
        public void hide() {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (web != null) { web.setAlpha(0f); }
                }
            });
        }

        @JavascriptInterface
        public void open() {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (app == null) { return; }
                    try {
                        Intent open = new Intent(app, JawnWebViewActivity.class);
                        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        app.startActivity(open);
                    } catch (Throwable t) {
                        JawnLog.append("companion overlay: could not open the manager: " + t);
                    }
                }
            });
        }

        @JavascriptInterface
        public void log(String message) {
            JawnLog.append("companion overlay: " + (message == null ? "" : message));
        }
    }

    // ---- drag ----

    private static final class Drag implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private int downX;
        private int downY;
        private boolean dragging;
        private boolean longPressed;
        private final Runnable longPress = new Runnable() {
            @Override public void run() {
                if (dragging || longPressed) { return; }
                longPressed = true;
                showContextMenu();
            }
        };

        @Override public boolean onTouch(View view, MotionEvent event) {
            if (params == null || app == null) { return false; }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    downX = params.x;
                    downY = params.y;
                    dragging = false;
                    longPressed = false;
                    ui.removeCallbacks(longPress);
                    ui.postDelayed(longPress, 550);
                    return false;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && Math.hypot(dx, dy) < dp(app, 8)) { return false; }
                    ui.removeCallbacks(longPress);
                    dragging = true;
                    params.x = Math.round(downX + dx);
                    params.y = Math.round(downY + dy);
                    clamp(params, app);
                    update();
                    return true;
                case MotionEvent.ACTION_UP:
                    ui.removeCallbacks(longPress);
                    if (longPressed) {
                        longPressed = false;
                        dragging = false;
                        return true;
                    }
                    if (dragging) {
                        remember(app, params, System.currentTimeMillis() + 30000L);
                    }
                    else if (event.getEventTime() - event.getDownTime() < 240) {
                        tapFace();
                    }
                    dragging = false;
                    return false;
                case MotionEvent.ACTION_CANCEL:
                    ui.removeCallbacks(longPress);
                    longPressed = false;
                    if (dragging) {
                        remember(app, params, System.currentTimeMillis() + 30000L);
                    }
                    dragging = false;
                    return false;
                default:
                    return false;
            }
        }
    }


    // ---- the speech bubble -------------------------------------------------

    /** One tap: the face's own bubble, with the Guide's brain behind it. */
    private static void showBubble() {
        if (app == null || window == null) { return; }
        if (bubble != null) {
            if (bubbleInput != null) {
                bubbleInput.requestFocus();
                showKeyboard(bubbleInput);
            }
            return;
        }
        bubbleTranscript.setLength(0);
        bubbleTranscript.append("Hi - what's on your mind?");
        bubblePending = "";
        bubbleBusy = false;

        LinearLayout root = new LinearLayout(app);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(app, 14), dp(app, 10), dp(app, 14), dp(app, 12));
        root.setBackground(panelBackground());
        root.setElevation(dp(app, 10));

        LinearLayout head = new LinearLayout(app);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(app);
        name.setText("Jawn");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(15);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bubbleMic = new Button(app);
        bubbleMic.setText("Mic");
        bubbleMic.setTextSize(11);
        bubbleMic.setAllCaps(false);
        bubbleMic.setTextColor(0xFFFFFFFF);
        bubbleMic.setBackground(buttonBackground(0xFF3B4452));
        bubbleMic.setMinWidth(0);
        bubbleMic.setMinimumWidth(0);
        bubbleMic.setPadding(dp(app, 6), 0, dp(app, 6), 0);
        bubbleMic.setOnClickListener(v -> toggleListening());
        head.addView(bubbleMic, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        Button close = new Button(app);
        close.setText("x");
        close.setTextSize(15);
        close.setTextColor(0xFFB8C0CC);
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setMinWidth(0);
        close.setMinimumWidth(0);
        close.setPadding(dp(app, 6), 0, dp(app, 6), 0);
        close.setOnClickListener(v -> hideBubble());
        head.addView(close);
        root.addView(head);

        bubbleScroll = new ScrollView(app);
        bubbleReply = new TextView(app);
        bubbleReply.setTextColor(0xFFEDEDED);
        bubbleReply.setTextSize(13);
        bubbleReply.setLineSpacing(dp(app, 2), 1f);
        bubbleReply.setPadding(0, dp(app, 4), 0, dp(app, 6));
        bubbleScroll.addView(bubbleReply);
        bubbleScroll.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(app, 128)));
        root.addView(bubbleScroll);

        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        bubbleInput = new EditText(app);
        bubbleInput.setHint("Ask Jawn...");
        bubbleInput.setHintTextColor(0xFF8A94A6);
        bubbleInput.setTextColor(0xFFEDEDED);
        bubbleInput.setTextSize(13);
        bubbleInput.setSingleLine(true);
        bubbleInput.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bubbleInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        bubbleInput.setBackground(inputBackground());
        bubbleInput.setPadding(dp(app, 8), dp(app, 6), dp(app, 8), dp(app, 6));
        bubbleInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_NULL) {
                sendBubble();
                return true;
            }
            return false;
        });
        row.addView(bubbleInput, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        bubbleSend = new Button(app);
        bubbleSend.setText("Send");
        bubbleSend.setTextSize(11);
        bubbleSend.setAllCaps(false);
        bubbleSend.setTextColor(0xFFFFFFFF);
        bubbleSend.setBackground(buttonBackground(0xFF2A7FA0));
        bubbleSend.setMinWidth(0);
        bubbleSend.setMinimumWidth(0);
        bubbleSend.setPadding(dp(app, 4), 0, dp(app, 4), 0);
        bubbleSend.setOnClickListener(v -> sendBubble());
        row.addView(bubbleSend, new LinearLayout.LayoutParams(
            dp(app, 52), LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(row);

        int screenW = screen(app)[0];
        int width = Math.min(dp(app, 300), screenW - dp(app, 24));
        bubbleParams = new WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.START;
        bubbleParams.x = Math.max(dp(app, 12), (screenW - width) / 2);
        bubbleParams.y = topInset(app) + dp(app, 12);
        bubbleParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        try {
            window.addView(root, bubbleParams);
            bubble = root;
            bubbleRoot = root;
            paintBubble();
            root.post(() -> {
                if (bubbleInput != null) {
                    bubbleInput.requestFocus();
                    showKeyboard(bubbleInput);
                }
            });
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no bubble: " + t);
            bubble = null;
            bubbleRoot = null;
        }
    }

    private static void hideBubble() {
        stopGuidePoll();
        if (bubble != null) {
            hideKeyboard(bubble);
            if (window != null) {
                try { window.removeView(bubble); } catch (Throwable ignored) { }
            }
        }
        bubble = null;
        bubbleRoot = null;
        bubbleScroll = null;
        bubbleReply = null;
        bubbleInput = null;
        bubbleSend = null;
        bubbleMic = null;
        bubbleParams = null;
        bubbleBusy = false;
        bubblePending = "";
    }

    private static void paintBubble() {
        if (bubbleReply == null) { return; }
        StringBuilder text = new StringBuilder(bubbleTranscript);
        if (bubblePending.length() > 0) {
            text.append("\n\nYou: ").append(bubblePending);
            if (bubbleBusy) { text.append("\nJawn: ..."); }
        }
        bubbleReply.setText(text.toString());
        if (bubbleScroll != null) {
            bubbleScroll.post(() -> bubbleScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static Runnable bubbleGuidePoll;
    private static String bubbleGuideSaid = "";
    private static WebView bubbleGuidePage;
    private static long bubbleGuideDeadline;

    private static void sendBubble() {
        if (bubbleInput == null || bubbleBusy) { return; }
        String said = bubbleInput.getText().toString().trim();
        if (said.isEmpty()) { return; }
        bubbleInput.setText("");
        bubblePending = said;
        bubbleBusy = true;
        if (bubbleSend != null) { bubbleSend.setEnabled(false); }
        paintBubble();
        final Context context = app;
        final WebView page = managerPage;
        new Thread(() -> {
            String model = managerGuideModel(context);
            ui.post(() -> {
                if (page == null) {
                    askGuideNative(context, said, model);
                    return;
                }
                String js = "(function(){try{"
                    + "window.jawnosCompanionGuideModel=" + JSONObject.quote(model) + ";"
                    + "if(typeof thejawnBubbleSend!=='function'){return 'no';}"
                    + "if(typeof thejawnBubbleChatClear==='function'){thejawnBubbleChatClear();}"
                    + "thejawnBubbleSend(" + JSONObject.quote(said) + ");"
                    + "return 'ok';}catch(e){return 'err';}})()";
                page.evaluateJavascript(js, value -> {
                    if (value != null && value.contains("ok")) {
                        startGuidePoll(page, said);
                    }
                    else {
                        askGuideNative(context, said, model);
                    }
                });
            });
        }, "jawn-companion-guide").start();
    }

    /** The page's own bubble turn has the full Guide: model, context, actions
     *  and the in-place chat. The native bubble only reads the reply it writes. */
    private static void startGuidePoll(WebView page, String said) {
        stopGuidePoll();
        bubbleGuideSaid = said;
        bubbleGuidePage = page;
        bubbleGuideDeadline = System.currentTimeMillis() + 90000L;
        bubbleGuidePoll = new Runnable() {
            @Override public void run() {
                if (bubble == null || bubbleGuidePage == null) {
                    bubbleGuidePoll = null;
                    return;
                }
                if (System.currentTimeMillis() > bubbleGuideDeadline) {
                    finishGuide("The Guide did not answer. Double-tap to open the conversation.");
                    return;
                }
                bubbleGuidePage.evaluateJavascript(
                    "(function(){var el=document.querySelector('#thejawn_companion .thejawn_bubble_chat .thejawn_bubble_reply');"
                        + "return el?el.textContent:'';})()",
                    value -> {
                        String text = decodeJsString(value);
                        if (!text.isEmpty() && !text.contains("Thinking")) {
                            finishGuide(text);
                        }
                        else {
                            ui.postDelayed(bubbleGuidePoll, 600);
                        }
                    });
            }
        };
        ui.postDelayed(bubbleGuidePoll, 600);
    }

    private static void stopGuidePoll() {
        if (bubbleGuidePoll != null) {
            ui.removeCallbacks(bubbleGuidePoll);
            bubbleGuidePoll = null;
        }
        bubbleGuidePage = null;
        bubbleGuideSaid = "";
    }

    private static void finishGuide(String reply) {
        stopGuidePoll();
        if (bubble == null) { return; }
        bubbleTranscript.append("\n\nYou: ").append(bubbleGuideSaid)
            .append("\nJawn: ").append(reply);
        bubblePending = "";
        bubbleBusy = false;
        if (bubbleSend != null) { bubbleSend.setEnabled(true); }
        paintBubble();
        if (bubbleInput != null) { bubbleInput.requestFocus(); }
    }

    private static String decodeJsString(String value) {
        if (value == null || "null".equals(value)) { return ""; }
        try {
            return new JSONArray("[" + value + "]").optString(0, "");
        } catch (Throwable ignored) {
            return value;
        }
    }

    /** Fallback when the manager page is not up: the same acting turn over
     *  HTTP, with the selected model. It can say, but only the page can run
     *  the browser actions. */
    private static void askGuideNative(Context context, String said, String model) {
        String thread = "";
        try {
            JSONArray messages = new JSONArray();
            JSONObject line = new JSONObject();
            line.put("role", "user");
            line.put("content", said);
            messages.put(line);
            thread = messages.toString();
        } catch (Throwable ignored) { }
        String body = "transcript=" + urlEncode(thread)
            + "&context=" + urlEncode("{}")
            + "&topic=&conversation=thejawn_bubble&model=" + urlEncode(model)
            + "&unlock=";
        String raw = model.isEmpty() ? null : managerPost(context, "/manager/help/act", body);
        String answer = "";
        String error = "";
        try {
            JSONObject json = new JSONObject(raw == null ? "{}" : raw);
            error = json.optString("error", "");
            JSONObject action = json.optJSONObject("action");
            if (action != null) {
                answer = action.optString("text", "");
                if (answer.isEmpty()) {
                    String verb = action.optString("action", "");
                    if (!verb.isEmpty() && !"say".equals(verb)
                            && !"ask".equals(verb) && !"done".equals(verb)) {
                        answer = "I can do that in the Guide.";
                    }
                }
            }
            if (answer.isEmpty() && json.optBoolean("thinking", false)) {
                answer = "The Guide is thinking. Double-tap to open the conversation.";
            }
        } catch (Throwable ignored) { }
        if (answer.isEmpty()) {
            if (!error.isEmpty()) { answer = error; }
            else if (model.isEmpty()) { answer = "No model is selected for the Guide. Double-tap to open it and choose one."; }
            else { answer = "The Guide did not answer. Double-tap to open the conversation."; }
        }
        final String reply = answer;
        final String asked = said;
        ui.post(() -> {
            if (bubble == null) { return; }
            bubbleTranscript.append("\n\nYou: ").append(asked)
                .append("\nJawn: ").append(reply);
            bubblePending = "";
            bubbleBusy = false;
            if (bubbleSend != null) { bubbleSend.setEnabled(true); }
            paintBubble();
            if (bubbleInput != null) { bubbleInput.requestFocus(); }
        });
    }


    /** The page's live reading: the native ring/badge around the face, the
     *  same symbol the web and desktop Jawns show. */
    private static void showListeningRing(boolean on) {
        if (app == null || window == null) { return; }
        if (!on) { hideListeningRing(); return; }
        if (listeningRing != null) { positionListeningRing(); return; }
        int faceW = params == null ? dp(app, 56) : params.width;
        int faceH = params == null ? dp(app, 67) : params.height;
        int width = faceW + dp(app, 24);
        int height = faceH + dp(app, 44);
        FrameLayout root = new FrameLayout(app);
        root.setBackgroundColor(Color.TRANSPARENT);

        View ring = new View(app);
        GradientDrawable border = new GradientDrawable();
        border.setShape(GradientDrawable.OVAL);
        border.setColor(Color.TRANSPARENT);
        border.setStroke(Math.max(2, dp(app, 2)), 0xFFFFD400);
        ring.setBackground(border);
        FrameLayout.LayoutParams ringLp = new FrameLayout.LayoutParams(
            faceW, faceH, Gravity.TOP | Gravity.START);
        ringLp.leftMargin = dp(app, 12);
        ringLp.topMargin = dp(app, 28);
        root.addView(ring, ringLp);

        TextView badge = new TextView(app);
        badge.setText("\u25cf Listening");
        badge.setTextSize(10);
        badge.setTextColor(0xFF111111);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFFFFD400);
        pill.setCornerRadius(dp(app, 10));
        badge.setBackground(pill);
        badge.setPadding(dp(app, 7), dp(app, 1), dp(app, 7), dp(app, 1));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        badgeLp.topMargin = dp(app, 2);
        root.addView(badge, badgeLp);

        listeningParams = new WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        listeningParams.gravity = Gravity.TOP | Gravity.START;
        listeningParams.x = (params == null ? 0 : params.x) - dp(app, 12);
        listeningParams.y = (params == null ? 0 : params.y) - dp(app, 28);
        try {
            window.addView(root, listeningParams);
            listeningRing = root;
            positionListeningRing();
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no listening ring: " + t);
            listeningRing = null;
            listeningParams = null;
        }
    }

    private static void positionListeningRing() {
        if (listeningRing == null || listeningParams == null || params == null || app == null) { return; }
        listeningParams.x = params.x - dp(app, 12);
        listeningParams.y = params.y - dp(app, 28);
        clamp(listeningParams, app);
        try { window.updateViewLayout(listeningRing, listeningParams); } catch (Throwable ignored) { }
    }

    private static void hideListeningRing() {
        if (listeningRing != null && window != null) {
            try { window.removeView(listeningRing); } catch (Throwable ignored) { }
        }
        listeningRing = null;
        listeningParams = null;
    }

    /** The phone's own recogniser: the keyboard bridge, with a native listener
     *  so the overlay reacts to the real transitions, not a JS string. */
    private static void ensureSpeech() {
        if (speech != null || app == null) { return; }
        JawnSpeech bridge = new JawnSpeech(app, script -> {
            WebView page = web;
            if (page == null) { return; }
            page.post(() -> {
                try { page.evaluateJavascript(script, null); } catch (Throwable ignored) { }
            });
        });
        bridge.setListener(new JawnSpeech.Listener() {
            @Override public void state(String state, String detail) {
                ui.post(() -> onSpeechState(state, detail));
            }
            @Override public void result(String text, boolean isFinal) {
                if (!isFinal) { return; }
                ui.post(() -> onSpeechResult(text));
            }
        });
        speech = bridge;
    }

    /** The audio recorder the page uses when the phone's recogniser cannot
     *  answer. The page posts the clip to /manager/dictate, where the Plat
     *  transcription role's whisper.cpp fallback reads it. */
    private static void ensureRecorder() {
        if (recorder != null || app == null) { return; }
        recorder = new JawnRecorder(app, script -> {
            WebView page = web;
            if (page == null) { return; }
            page.post(() -> {
                try { page.evaluateJavascript(script, null); } catch (Throwable ignored) { }
            });
        });
    }

    private static void cancelVoiceFallbackTimeout() {
        if (voiceFallbackTimeout != null) {
            ui.removeCallbacks(voiceFallbackTimeout);
            voiceFallbackTimeout = null;
        }
    }

    private static boolean canRecord() {
        return app != null && ContextCompat.checkSelfPermission(app,
                Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    /** A double tap: start the phone's own recognizer, not the house listener. */
    private static void startListening() {
        hideBubble();
        hideContextMenu();
        startNativeListening();
    }

    /** The ring waits for the recognizer's own `listening`; nothing is drawn
     *  before there is something actually hearing. */
    private static void startNativeListening() {
        if (app == null) { return; }
        hideListeningRing();
        cancelVoiceFallbackTimeout();
        voiceFallback = false;
        if (!canRecord()) {
            voiceRequested = false;
            voiceListening = false;
            updateMicLabel();
            voiceNotice("Allow the microphone to let Jawn listen. Open Android "
                + "settings, allow Microphone for JawnOS, then double-tap again.");
            return;
        }
        ensureSpeech();
        if (speech == null || !speech.available()) {
            // No Android recogniser: go straight to the local recorder, which
            // the Plat transcription role reads with whisper.cpp.
            startRecorderFallback("unavailable");
            return;
        }
        voiceStopping = false;
        voiceRequested = true;
        voiceListening = false;
        updateMicLabel();
        speech.start("en-US");
    }

    /** The recogniser could not answer. The page records one clip with
     *  JawnRecorder and posts it to /manager/dictate; the Plat role's
     *  whisper.cpp fallback transcribes it. */
    private static void startRecorderFallback(String detail) {
        final String why = (detail == null) ? "" : detail;
        voiceRequested = true;
        voiceListening = false;
        voiceFallback = false;
        hideListeningRing();
        updateMicLabel();
        WebView page = web;
        if (page == null || recorder == null) {
            voiceRequested = false;
            voiceNotice(voiceFailure(why));
            return;
        }
        page.post(() -> {
            try {
                page.evaluateJavascript("window.jawnOverlayFallback&&window.jawnOverlayFallback("
                    + JSONObject.quote(why) + ");", null);
            } catch (Throwable ignored) { }
        });
        cancelVoiceFallbackTimeout();
        voiceFallbackTimeout = () -> {
            voiceFallbackTimeout = null;
            if (voiceRequested && !voiceFallback) {
                voiceRequested = false;
                voiceListening = false;
                voiceNotice(voiceFailure(why));
            }
        };
        ui.postDelayed(voiceFallbackTimeout, 1800);
    }

    /** A second double tap (or the bubble's Stop) stops at once. */
    private static void stopNativeListening() {
        voiceStopping = true;
        cancelVoiceFallbackTimeout();
        voiceRequested = false;
        voiceListening = false;
        if (voiceFallback) {
            WebView page = web;
            if (page != null) {
                page.post(() -> {
                    try {
                        page.evaluateJavascript(
                            "window.JawnRecorder&&window.JawnRecorder.stop();", null);
                    } catch (Throwable ignored) { }
                });
            }
        }
        voiceFallback = false;
        if (speech != null) { speech.stop(); }
        hideListeningRing();
        updateMicLabel();
        ui.postDelayed(() -> { voiceStopping = false; }, 1500);
    }

    private static void toggleListening() {
        if (voiceRequested || voiceListening || voiceFallback) { stopNativeListening(); }
        else { startNativeListening(); }
    }

    private static void onSpeechState(String state, String detail) {
        if ("listening".equals(state)) {
            cancelVoiceFallbackTimeout();
            voiceStopping = false;
            voiceFallback = false;
            voiceRequested = true;
            voiceListening = true;
            updateMicLabel();
            showListeningRing(true);
            return;
        }
        if ("stopped".equals(state)) {
            // While the recorder fallback owns the microphone, the recogniser's
            // stop is not the end of the listening turn.
            if (voiceFallback) { return; }
            voiceRequested = false;
            voiceListening = false;
            hideListeningRing();
            updateMicLabel();
            return;
        }
        if ("error".equals(state)) {
            // The recogniser answers an explicit stop with no-speech on many
            // phones; that is not a failure to report.
            if (voiceStopping) {
                voiceRequested = false;
                voiceListening = false;
                hideListeningRing();
                updateMicLabel();
                return;
            }
            // A missing or offline recogniser is exactly what the local
            // recorder and whisper.cpp are for. The page owns that clip.
            if (recorder != null
                    && ("unavailable".equals(detail) || "network".equals(detail)
                        || "busy".equals(detail) || "no-speech".equals(detail)
                        || "language".equals(detail))) {
                startRecorderFallback(detail);
                return;
            }
            voiceRequested = false;
            voiceListening = false;
            hideListeningRing();
            updateMicLabel();
            voiceNotice(voiceFailure(detail));
        }
    }

    private static String voiceFailure(String detail) {
        if ("permission".equals(detail)) {
            return "Jawn needs the microphone. Allow Microphone for JawnOS in "
                + "Android settings, then double-tap to listen.";
        }
        if ("network".equals(detail)) {
            return "The speech service needs a network connection.";
        }
        if ("busy".equals(detail)) {
            return "The microphone is busy. Wait a moment and double-tap again.";
        }
        if ("no-speech".equals(detail)) {
            return "I did not catch that. Double-tap to try again.";
        }
        if ("language".equals(detail)) {
            return "This phone's speech service does not support that language.";
        }
        return "Speech recognition is not available right now. Double-tap to try again.";
    }

    /** A final phrase becomes a Guide turn through the bubble's own send path. */
    private static void onSpeechResult(String text) {
        cancelVoiceFallbackTimeout();
        voiceStopping = false;
        voiceFallback = false;
        voiceRequested = false;
        voiceListening = false;
        hideListeningRing();
        updateMicLabel();
        String said = text == null ? "" : text.trim();
        if (said.isEmpty()) { return; }
        if (bubble == null) { showBubble(); }
        if (bubble == null || bubbleInput == null) { return; }
        bubbleInput.setText(said);
        sendBubble();
    }

    private static void voiceNotice(String message) {
        if (app == null) { return; }
        if (bubble == null) { showBubble(); }
        if (bubble == null) { return; }
        bubbleTranscript.append("\n\n").append(message);
        paintBubble();
    }

    private static void updateMicLabel() {
        if (bubbleMic == null) { return; }
        bubbleMic.setText((voiceRequested || voiceListening || voiceFallback) ? "Stop" : "Mic");
        bubbleMic.setEnabled(true);
    }

    private static void showKeyboard(View view) {
        if (view == null) { return; }
        try {
            InputMethodManager imm = (InputMethodManager)
                app.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) { imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT); }
        } catch (Throwable ignored) { }
    }

    private static void hideKeyboard(View view) {
        if (view == null || app == null) { return; }
        try {
            InputMethodManager imm = (InputMethodManager)
                app.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) { imm.hideSoftInputFromWindow(view.getWindowToken(), 0); }
        } catch (Throwable ignored) { }
    }

    private static GradientDrawable panelBackground() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xF21B1D21);
        d.setCornerRadius(dp(app, 14));
        d.setStroke(Math.max(1, dp(app, 1)), 0xFF3A3F47);
        return d;
    }

    private static GradientDrawable inputBackground() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xFF272A30);
        d.setCornerRadius(dp(app, 8));
        d.setStroke(Math.max(1, dp(app, 1)), 0xFF4A5260);
        return d;
    }

    private static GradientDrawable buttonBackground(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(app, 8));
        return d;
    }

    private static int topInset(Context context) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                return wm.getCurrentWindowMetrics().getWindowInsets()
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout()).top;
            } catch (Throwable ignored) { }
        }
        return dp(context, 24);
    }


    // ---- the shared context menu (a long press) ----------------------------

    private static void showContextMenu() {
        if (app == null || window == null) { return; }
        hideBubble();
        hideContextMenu();
        final Context context = app;
        new Thread(() -> {
            String specRaw = managerGet(context, "/manager/sound/wake/menu");
            String stateRaw = managerGet(context, "/manager/sound/wake/companion?state=1");
            ui.post(() -> buildContextMenu(specRaw, stateRaw));
        }, "jawn-companion-menu").start();
    }

    private static void buildContextMenu(String specRaw, String stateRaw) {
        if (app == null || window == null) { return; }
        JSONObject spec;
        JSONArray groups;
        try {
            spec = new JSONObject(specRaw == null ? "{}" : specRaw);
            groups = spec.optJSONArray("groups");
            if (groups == null || groups.length() == 0) {
                spec = new JSONObject(FALLBACK_MENU);
                groups = spec.optJSONArray("groups");
            }
        } catch (Throwable t) {
            try {
                spec = new JSONObject(FALLBACK_MENU);
                groups = spec.optJSONArray("groups");
            } catch (Throwable again) {
                return;
            }
        }
        if (groups == null) { return; }
        // The phone's own recognizer is the authority now: the house listener
        // is not running on Android, so never trust the spec's stale flag.
        contextMenuListening = voiceRequested || voiceListening || voiceFallback;
        contextMenuSurface = "desktop";
        contextMenuStatus = "active";
        try {
            JSONObject state = new JSONObject(stateRaw == null ? "{}" : stateRaw);
            contextMenuStatus = state.optString("status", "active");
        } catch (Throwable ignored) { }

        LinearLayout root = new LinearLayout(app);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(app, 5), dp(app, 5), dp(app, 5), dp(app, 5));
        root.setBackground(panelBackground());
        root.setElevation(dp(app, 12));
        for (int g = 0; g < groups.length(); g++) {
            JSONObject group = groups.optJSONObject(g);
            if (group == null) { continue; }
            String head = group.optString("head", "");
            if (!head.isEmpty() && !"null".equals(head)) {
                TextView title = new TextView(app);
                title.setText(head.toUpperCase());
                title.setTextSize(10);
                title.setTextColor(0xFF9AA4B2);
                title.setPadding(dp(app, 8), dp(app, 6), dp(app, 8), dp(app, 2));
                root.addView(title, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            JSONArray items = group.optJSONArray("items");
            if (items == null) { continue; }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) { continue; }
                String id = item.optString("id", "");
                if (id.isEmpty()) { continue; }
                boolean radio = "radio".equals(item.optString("kind", ""));
                boolean checked = radio && contextMenuChecked(id);
                String label = item.optString("label", id);
                if ("listen:toggle".equals(id)) {
                    label = contextMenuListening ? "Stop listening" : "Start listening";
                }
                Button row = new Button(app);
                row.setText((radio ? (checked ? "\u2713 " : "   ") : "") + label);
                row.setAllCaps(false);
                row.setTextSize(13);
                row.setTextColor(0xFFEDEDED);
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setBackgroundColor(Color.TRANSPARENT);
                row.setMinHeight(0);
                row.setMinimumHeight(0);
                row.setPadding(dp(app, 8), dp(app, 2), dp(app, 8), dp(app, 2));
                final String act = id;
                row.setOnClickListener(v -> menuAct(act));
                root.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            if (g < groups.length() - 1) {
                View line = new View(app);
                line.setBackgroundColor(0x33FFFFFF);
                root.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(app, 1))));
            }
        }

        int[] screen = screen(app);
        int width = Math.min(dp(app, 232), screen[0] - dp(app, 16));
        int faceX = params == null ? 0 : params.x;
        int faceY = params == null ? 0 : params.y;
        int faceW = params == null ? 0 : params.width;
        int faceH = params == null ? 0 : params.height;
        contextMenuParams = new WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        contextMenuParams.gravity = Gravity.TOP | Gravity.START;
        contextMenuParams.x = Math.max(dp(app, 8),
            Math.min(faceX + faceW - width, screen[0] - width - dp(app, 8)));
        contextMenuParams.y = faceY + faceH + dp(app, 8);
        root.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                hideContextMenu();
            }
            return false;
        });
        try {
            window.addView(root, contextMenuParams);
            contextMenu = root;
            root.post(() -> {
                if (contextMenu == null || app == null) { return; }
                int h = root.getHeight();
                int y = faceY + faceH + dp(app, 8);
                if (y + h > screen(app)[1] - dp(app, 8)) {
                    y = Math.max(topInset(app) + dp(app, 8), faceY - h - dp(app, 8));
                }
                contextMenuParams.y = y;
                clampUsable(contextMenuParams, app);
                updateContextMenu();
            });
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no context menu: " + t);
            contextMenu = null;
        }
    }

    private static boolean contextMenuChecked(String id) {
        if (id.startsWith("status:")) { return id.substring(7).equals(contextMenuStatus); }
        if ("position:pin".equals(id)) { return System.currentTimeMillis() < manualUntil; }
        if ("surface:webui".equals(id)) { return !"desktop".equals(contextMenuSurface); }
        if ("surface:desktop".equals(id)) { return "desktop".equals(contextMenuSurface); }
        return false;
    }

    private static void updateContextMenu() {
        if (contextMenu == null || window == null || contextMenuParams == null) { return; }
        try { window.updateViewLayout(contextMenu, contextMenuParams); } catch (Throwable ignored) { }
    }

    private static void hideContextMenu() {
        if (contextMenu != null && window != null) {
            try { window.removeView(contextMenu); } catch (Throwable ignored) { }
        }
        contextMenu = null;
        contextMenuParams = null;
    }

    private static void menuAct(final String id) {
        hideContextMenu();
        if (id == null || id.isEmpty()) { return; }
        final Context context = app;
        if (id.startsWith("status:")) {
            final String next = id.substring(7);
            new Thread(() -> managerPost(context, "/manager/setting_setter",
                "app=health&setting=thejawn_companion_status&value=" + urlEncode(next))).start();
            if (web != null) {
                web.postDelayed(() -> { if (web != null) web.reload(); }, 500);
            }
            return;
        }
        if ("position:pin".equals(id)) {
            manualUntil = System.currentTimeMillis() + 365L * 24L * 60L * 60L * 1000L;
            if (context != null && params != null) {
                prefs(context).edit()
                    .putLong("manual_until", manualUntil)
                    .putInt("x", params.x)
                    .putInt("y", params.y)
                    .apply();
            }
            return;
        }
        if ("outfit:next".equals(id)) {
            if (web != null) {
                web.evaluateJavascript(
                    "window.jawnosOverlayNextOutfit && window.jawnosOverlayNextOutfit();", null);
            }
            return;
        }
        if ("listen:toggle".equals(id)) {
            if (voiceRequested || voiceListening || voiceFallback) { stopNativeListening(); }
            else { startNativeListening(); }
            return;
        }
        if ("open:webui".equals(id)) {
            openConversation();
            return;
        }
        if ("open:ui".equals(id) || "open:desktop".equals(id)) {
            new Bridge().open();
            return;
        }
        if ("surface:webui".equals(id)) {
            hideListeningRing();
            new Thread(() -> managerPost(context, "/manager/sound/wake/surface", "surface=webui")).start();
            final WebView page = managerPage;
            if (page != null) {
                page.post(() -> page.evaluateJavascript(
                    "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay(false);", null));
            }
            JawnCompanionOverlay.hide(context);
            return;
        }
        if ("surface:desktop".equals(id)) {
            hideBubble();
            final WebView page = managerPage;
            if (page != null) {
                page.post(() -> page.evaluateJavascript(
                    "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay(true);", null));
            }
            if (web == null) {
                show(context);
            }
            else {
                web.setVisibility(View.VISIBLE);
                web.setAlpha(1f);
            }
            return;
        }
        if ("quit:jawn".equals(id)) {
            hideBubble();
            hideListeningRing();
            final WebView page = managerPage;
            if (page != null) {
                page.post(() -> page.evaluateJavascript(
                    "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay(true);", null));
            }
            JawnCompanionOverlay.hide(context);
            return;
        }
    }

    // ---- the Guide conversation (a double tap) -----------------------------

    private static void tapFace() {
        long now = System.currentTimeMillis();
        if (now - lastTapAt < 320) {
            lastTapAt = 0;
            if (tapPending != null) {
                ui.removeCallbacks(tapPending);
                tapPending = null;
            }
            if (voiceRequested || voiceListening || voiceFallback) { stopNativeListening(); }
            else { startListening(); }
            return;
        }
        lastTapAt = now;
        if (tapPending != null) { ui.removeCallbacks(tapPending); }
        tapPending = () -> {
            tapPending = null;
            if (bubble == null) { showBubble(); }
            else { hideBubble(); }
        };
        ui.postDelayed(tapPending, 320);
    }

    private static void openConversation() {
        ui.post(() -> {
            Context context = app;
            if (context == null) { return; }
            pendingConverse = true;
            WebView page = managerPage;
            String current = null;
            try { current = page == null ? null : page.getUrl(); } catch (Throwable ignored) { }
            try {
                Intent open = new Intent(context, JawnWebViewActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                if (page == null || current == null || current.indexOf("/manager") < 0) {
                    open.putExtra(JawnWebViewActivity.EXTRA_URL,
                        JawnLauncher.getManagerUrl(context, JawnLauncher.getJawnPort(context)));
                }
                context.startActivity(open);
            } catch (Throwable t) {
                JawnLog.append("companion overlay: could not open the manager: " + t);
            }
            if (page != null) {
                page.postDelayed(() -> {
                    injectConversation(page);
                    pendingConverse = false;
                }, 500);
            }
        });
    }

    /** The manager loaded after a conversation was asked for from cold. */
    public static void converseIfPending(WebView page) {
        if (!pendingConverse || page == null) { return; }
        pendingConverse = false;
        page.postDelayed(() -> injectConversation(page), 700);
    }

    private static void injectConversation(WebView page) {
        if (page == null) { return; }
        String js = "(function(){try{"
            + "if(typeof assistantOpen==='function'){var p=assistantOpen();"
            + "if(p&&p.length&&typeof assistantConversationOn==='function'){"
            + "assistantConversationOn(p);"
            + "if(typeof assistantConversationListen==='function'){assistantConversationListen(p);}"
            + "}return 'ok';}"
            + "if(typeof appWindowOpener==='function'){appWindowOpener('help',Date.now(),{visible:'yes'});return 'open';}"
            + "return 'none';}catch(e){return 'error';}})()";
        page.evaluateJavascript(js, null);
        // The Help app may still be loading when the page first answers. A
        // second beat finds assistantOpen and turns the panel into the live
        // conversation, the same path the page's own double-click takes.
        page.postDelayed(() -> page.evaluateJavascript(js, null), 2200);
    }

    // ---- the house's own endpoints -----------------------------------------

    private static String managerGuideModel(Context context) {
        String html = managerGet(context, "/manager/help");
        if (html == null) { return ""; }
        Matcher select = Pattern.compile("id=\"help_model\"[^>]*value=\"([^\"]*)\"").matcher(html);
        if (select.find()) { return select.group(1); }
        Matcher option = Pattern.compile("<option value=\"([^\"]*)\" selected").matcher(html);
        if (option.find()) { return option.group(1); }
        return "";
    }

    private static String managerGet(Context context, String path) {
        return managerRequest(context, path, null);
    }

    private static String managerPost(Context context, String path, String body) {
        return managerRequest(context, path, body);
    }

    private static String managerRequest(Context context, String path, String body) {
        if (context == null) { return null; }
        HttpURLConnection conn = null;
        try {
            int port = JawnLauncher.getJawnPort(context);
            String origin = "https://" + JawnLauncher.managerHost(context) + ":" + port;
            conn = (HttpURLConnection) new URL(origin + path).openConnection();
            JawnPhoneBridge.trustHouse(conn);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Accept", "application/json");
            String cookie = JawnPhoneBridge.presidentCookie(context, origin, port);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }
            if (body != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8");
                OutputStream out = conn.getOutputStream();
                out.write(body.getBytes("UTF-8"));
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return readText(in);
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    private static String readText(InputStream in) {
        if (in == null) { return null; }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] bytes = new byte[4096];
            int n;
            while ((n = in.read(bytes)) > 0) { buffer.write(bytes, 0, n); }
            return buffer.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static String urlEncode(String value) {
        try { return URLEncoder.encode(value == null ? "" : value, "UTF-8"); }
        catch (Throwable t) { return ""; }
    }

    // ---- screen on/off ----

    private static void startScreenReceiver(Context context) {
        if (screenReceiver != null) { return; }
        ScreenReceiver receiver = new ScreenReceiver();
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        try {
            ContextCompat.registerReceiver(context, receiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
            screenReceiver = receiver;
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no screen receiver: " + t);
        }
    }

    private static void stopScreenReceiver() {
        if (screenReceiver == null || app == null) { screenReceiver = null; return; }
        try { app.unregisterReceiver(screenReceiver); } catch (Throwable ignored) { }
        screenReceiver = null;
    }

    private static final class ScreenReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (web == null) { return; }
            String action = intent == null ? "" : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) { web.onPause(); }
            else if (Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) { web.onResume(); }
        }
    }
}
