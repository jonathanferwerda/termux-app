package com.jawnos.app;

import android.Manifest;
import android.animation.ValueAnimator;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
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
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.jawnos.app.JawnThejawn.T;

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
    /** When the manual spot was chosen (epoch ms, 0 when none): the overlay
        page ranks it against the manager page's own manual spot by recency,
        so the person's newest choice is #1 on the phone. */
    private static long manualAt;
    /** The manual spot as a raw window origin in display pixels, or
        Integer.MIN_VALUE when no manual spot was ever stored. */
    private static int manualX = Integer.MIN_VALUE;
    private static int manualY = Integer.MIN_VALUE;
    /** True from finger-down to finger-up while the native window owns the
     *  placement: no automatic move may fight a drag in flight. */
    private static volatile boolean draggingNow;
    /** The face's Y before the soft keyboard pushed him up, restored when
     *  the keyboard closes; null when no dodge is in flight. */
    private static Integer facePreImeY;
    private static int managerImeBottom;
    /** A manual drop while the keyboard is up is his new spot: the dodge
     *  must not haul him back up on the next poll beat. Cleared when the
     *  keyboard closes, so the next opening dodges him again. */
    private static volatile boolean imeDodgeSuppressed;
    /** After a keyboard restore, automatic moves hold off briefly so the
     *  restored spot is where he actually lands (the overlay page's avoid
     *  pass would otherwise immediately glide him elsewhere). */
    private static long imeRestoreHoldUntil;

    /** The manager activity reports the IME height here (its window gets
     *  the insets; this overlay window does not). While the keyboard is up
     *  the face steps up clear of the keys — he never sits on the keyboard
     *  — and returns to his spot when it closes. A drag in flight owns the
     *  placement, and a drop while the keyboard is up is his new spot. */
    public static void onManagerIme(final int imeBottomPx) {
        if (imeBottomPx != managerImeBottom) {
            try { JawnLog.append("companion ime: report " + imeBottomPx
                + " web=" + (web != null) + " params=" + (params != null)
                + " app=" + (app != null) + " dragging=" + draggingNow
                + " y=" + (params != null ? params.y : -1)); } catch (Throwable ignored) { }
        }
        ui.post(new Runnable() {
            @Override public void run() {
                managerImeBottom = Math.max(0, imeBottomPx);
                if (web == null || window == null || params == null || app == null) { return; }
                if (draggingNow) { return; }
                try {
                    if (managerImeBottom > 0) {
                        int keyboardTop = display(app)[1] - managerImeBottom;
                        int maxY = keyboardTop - params.height - dp(app, 8);
                        if (params.y > maxY && !imeDodgeSuppressed) {
                            boolean firstDodge = facePreImeY == null;
                            if (firstDodge) { facePreImeY = params.y; }
                            params.y = Math.max(-Math.round(insetTop * params.height), maxY);
                            clamp(params, app);
                            update();
                            /* The focused field's own row (the manager's
                               search capsule, a chat composer) hugs the
                               keys, so the keyboard-top park above can land
                               him on its far button. Ask the page where that
                               row starts and step clear of the whole row. */
                            if (firstDodge) { liftClearOfFocusedRow(); }
                        }
                    } else {
                        imeDodgeSuppressed = false;
                        if (facePreImeY != null) {
                            params.y = facePreImeY;
                            facePreImeY = null;
                            imeRestoreHoldUntil = System.currentTimeMillis() + 3000L;
                            clamp(params, app);
                            update();
                        }
                    }
                } catch (Throwable ignored) { }
            }
        });
    }
    /** After a keyboard dodge, ask the manager page for the focused
     *  field's row top (the field itself, or its search-capsule row when
     *  the field rides in one) and, when the park above still overlaps
     *  that row, lift him clear of it. The callback re-checks that the
     *  dodge is still in flight, so a keyboard already closed (or a
     *  manual drop meanwhile) is never fought. Page coords are CSS px;
     *  the page's on-screen origin converts them to window px. */
    private static void liftClearOfFocusedRow() {
        final WebView page = managerPage;
        if (page == null || app == null) { return; }
        try {
            page.evaluateJavascript(
                "(function(){var a=document.activeElement;"
                + "if(!a||a===document.body)return '-1';"
                + "var row=document.getElementById('search_entanglement');"
                + "var t=a.getBoundingClientRect();"
                + "if(row&&row.contains(a)){var rr=row.getBoundingClientRect();"
                + "if(rr.height>0)t=rr;}"
                + "return ''+t.top;})()",
                value -> {
                    try {
                        if (value == null || managerImeBottom <= 0
                                || facePreImeY == null || imeDodgeSuppressed
                                || draggingNow || web == null || params == null
                                || app == null) { return; }
                        String v = value.trim().replace("\"", "");
                        double topCss = Double.parseDouble(v);
                        if (!(topCss >= 0)) { return; }
                        noteManagerGeometry();
                        float density = Math.max(1f,
                            app.getResources().getDisplayMetrics().density);
                        int rowTopPx = managerOriginY
                            + Math.round((float) (topCss * density));
                        int clearY = rowTopPx - params.height - dp(app, 8);
                        /* Only when the park actually overlaps the row. */
                        if (params.y + params.height <= rowTopPx) { return; }
                        int minY = -Math.round(insetTop * params.height);
                        if (clearY < minY) { clearY = Math.min(minY, params.y); }
                        if (clearY >= params.y) { return; }
                        params.y = clearY;
                        clamp(params, app);
                        update();
                    } catch (Throwable ignored) { }
                });
        } catch (Throwable ignored) { }
    }

    /** IME-poll probe, the native mirror of the WebUI's
     *  thejawnCompanionTextInputFocused check: '1' while a visible text
     *  field (or its search row) holds focus on the manager page, else
     *  '0'. A '0' while a dodge is in flight is a keyboard episode the
     *  seeing sources never reported ending (search cancelled, field
     *  blurred): mark the estimate dismissed and forward 0 so the
     *  restore to his pre-keyboard spot actually fires and sticks. */
    private static void probeFocusedFieldGone() {
        probeFocusedField(false);
    }

    /** Rearm form of the probe: while an estimate dismissal stands that a
     *  focus-gone probe caused, ask again — a visible field focused ('1')
     *  is a new keyboard episode, so the dismissal clears and the estimate
     *  may dodge again. Without this a dismissal learned in one episode
     *  (search cancelled) suppresses every later dodge on devices where
     *  the estimate is the only reporting source. */
    private static void probeFocusedField(final boolean rearm) {
        final WebView page = managerPage;
        if (page == null) { return; }
        pollFocusQueryPending = true;
        pollFocusQueryAt = android.os.SystemClock.uptimeMillis();
        try {
            page.evaluateJavascript(
                "(function(){var a=document.activeElement;"
                + "if(!a||a===document.body)return '0';"
                + "var tag=(a.tagName||'').toLowerCase();"
                + "var text=tag==='textarea'||tag==='select'||!!a.isContentEditable;"
                + "if(tag==='input'){var t=(a.type||'text').toLowerCase();"
                + "text=['checkbox','radio','button','submit','reset','range','color','file'].indexOf(t)<0;}"
                + "if(!text)return '0';"
                + "var r=a.getBoundingClientRect();"
                + "if(!r||r.width<2||r.height<2)return '0';"
                + "var cs=getComputedStyle(a);"
                + "if(cs.display==='none'||cs.visibility==='hidden')return '0';"
                + "var row=a.closest?a.closest('#search_entanglement'):null;"
                + "if(row){var rr=row.getBoundingClientRect();var rs=getComputedStyle(row);"
                + "if(!rr||rr.width<2||rs.display==='none'||rs.visibility==='hidden')return '0';}"
                + "return '1';})()",
                value -> {
                    pollFocusQueryPending = false;
                    try {
                        if (value == null) { return; }
                        if (rearm) {
                            if (value.trim().equals("\"1\"")
                                    && dismissedByFocusGone && web != null) {
                                imeDismissed = false;
                                dismissedByFocusGone = false;
                                lastPolledIme = -1;
                            }
                            return;
                        }
                        /* Only an exact '0' undodges: a null/error reply
                           keeps the dodge (fail open to the old behaviour). */
                        if (!value.trim().equals("\"0\"")) { return; }
                        if (facePreImeY == null || imeDodgeSuppressed
                                || draggingNow || web == null) { return; }
                        imeDismissed = true;
                        dismissedByFocusGone = true;
                        lastPolledIme = 0;
                        onManagerIme(0);
                    } catch (Throwable ignored) { }
                });
        } catch (Throwable ignored) {
            pollFocusQueryPending = false;
        }
    }

    /** How long a manual drop (or the menu pin) holds. A deliberate drop is
     *  where the person put him, so it holds indefinitely in practice --
     *  the same span the pin already used -- not for a few seconds. */
    private static final long MANUAL_HOLD_MS = 365L * 24L * 60L * 60L * 1000L;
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
    // Double-tap converse: unlike a one-shot Ask, the mic reopens after each
    // answer until a second double tap or "bye jawn". The ring marks listening;
    // the bubble is separate and closing it never stops the mic.
    // Kept separate from voiceRequested so it survives the thinking gap
    // between turns.
    private static boolean voiceConverse;
    private static Runnable voiceFallbackTimeout;
    // A person's own stop must not be reported as "I did not catch that": the
    // recogniser often answers stopListening() with a no-speech error.
    private static boolean voiceStopping;
    // The phone's listening claim follows the whole listening session: the
    // first listen arms it, the stop/bye releases it.
    private static boolean phoneClaimed;
    // The passive wake-word claim carries the model's probability and SNR,
    // and waits for the arbiter before opening the microphone.
    private static volatile int phoneWakeConfidence;
    private static volatile int phoneWakeSnr;
    private static volatile boolean voiceFromWakeWord;
    private static volatile int phoneClaimGen;
    private interface ClaimCallback { void done(boolean granted, String holder); }

    // The WebUI companion's palette and metrics (templates/manager.html.ep).
    private static final int COL_PANEL = 0xFF1B1D21;
    private static final int COL_PANEL_2 = 0xFF272A30;
    private static final int COL_LINE = 0xFF3A3F47;
    private static final int COL_INK = 0xFFE9E6DC;
    private static final int COL_MUTED = 0xFF8A94A6;
    private static final int COL_YOU = 0xFF2B4A33;
    private static final int COL_THEM = 0xFF24394F;

    // The speech bubble is its own focusable overlay window: the face stays
    // NOT_FOCUSABLE so it never steals the keyboard, and only the bubble asks
    // for the caret. It mirrors the WebUI's .thejawn_bubble markup and CSS.
    private static BubbleFrame bubble;
    private static LinearLayout bubbleContent;
    private static TextView bubbleText;
    private static MaxHeightScrollView bubbleChatScroll;
    private static LinearLayout bubbleChat;
    private static TextView bubbleYou;
    private static TextView bubbleReply;
    private static TextView bubbleYouPrev;
    private static TextView bubbleReplyPrev;
    private static TextView bubbleOpen;
    private static TextView bubbleClose;
    private static LinearLayout bubbleActions;
    private static TextView bubbleAsk;
    private static TextView bubbleMore;
    private static TextView bubbleLess;
    private static TextView bubbleUp;
    private static TextView bubbleDown;
    private static EditText bubbleInput;
    private static LinearLayout bubbleComposer;
    private static HorizontalScrollView bubbleCaptureScroll;
    private static LinearLayout bubbleCaptureActions;
    private static LinearLayout bubbleShotPanel;
    private static EditText bubbleShotApp;
    private static LinearLayout bubbleShotSuggestions;
    private static LinearLayout bubbleContextRow;
    private static TextView bubbleContextLabel;
    private static TextView bubbleContextResult;
    private static LinearLayout bubbleContextChips;
    private static LinearLayout bubbleSuggestionsBox;
    private static BubbleScrollView bubbleScroll;
    private static WindowManager.LayoutParams bubbleParams;
    private static String bubbleSide = "above";
    private static String bubbleTextValue = "";
    private static String bubbleYouValue = "";
    private static String bubbleReplyValue = "";
    private static String bubbleYouPrevValue = "";
    private static String bubbleReplyPrevValue = "";
    private static boolean bubbleChatOpen;
    private static boolean bubbleBusy;
    // The native Guide panel: a floating overlay window on the shared
    // thejawn_bubble conversation, toggled by a fling, the Chat menu row and
    // the bubble's open icon. It does not launch the WebView app.
    private static LinearLayout panel;
    private static WindowManager.LayoutParams panelParams;
    private static LinearLayout panelChat;
    private static ScrollView panelScroll;
    private static EditText panelInput;
    private static TextView panelStatus;
    private static final List<String[]> panelTurns = new ArrayList<>();
    private static boolean panelLoading;
    private static int panelGeneration;
    private static int panelThreadGeneration;
    // Circle capture (Read / Copy / Screenshot / Translate / Detect): held in
    // memory, never written to the conversation thread or local exchange.
    private static boolean bubbleCaptureActive;
    private static String bubbleCaptureKind = "";
    private static String bubbleCaptureText = "";
    private static String bubbleCaptureImage = "";
    private static String bubbleCaptureShape = "";
    private static String bubbleCaptureMime = "image/png";
    // Screenshot chooser state.
    private static String bubbleShotSelectedApp = "";
    private static boolean bubbleShotSettingText;
    private static Runnable bubbleShotDebounce;
    private static int bubbleShotGeneration;
    // Context-aware tap state.
    private static boolean bubbleContextActive;
    private static JSONArray bubbleContextActions;
    private static String bubbleContextPackage = "";
    private static String bubbleContextApp = "";
    private static String bubbleContextTitle = "";
    private static String bubbleContextText = "";
    private static String bubbleContextSelection = "";
    private static int bubbleContextGeneration;
    private static int bubbleThreadGeneration;
    private static int bubbleCardWidth;
    private static boolean bubblePlacePosted;
    /** Soft-keyboard height in px while it is up (IME insets), else 0. */
    private static int bubbleImeHeight;
    private static long lastTapAt;
    private static Runnable tapPending;
    private static volatile boolean pendingConverse;
    private static volatile boolean pendingWebMeasure;
    private static volatile int webMeasureToken;
    private static volatile String pendingWebMeasureUrl = "";
    private static volatile String pendingWebMeasureApp = "";
    private static volatile String pendingWebMeasureTitle = "";

    // The server bubble row (/manager/thejawn/bubble), the WebUI/GTK parity:
    // baseline-at-load stays down, an arrival after load pops unsolicited for
    // ten seconds unless touched, and a closed line is remembered so the next
    // poll cannot resurrect it. Verdicts (accept/dismiss) ride rest/agenda only.
    private static final long BUBBLE_IDLE_MS = 10000L;
    private static boolean bubbleBaselineSeen;
    private static String bubbleBaselineId = "";
    private static String bubbleDismissedId = "";
    private static String bubbleShownId = "";
    private static String bubbleVerdictId = "";
    private static String bubbleLineId = "";
    private static String bubbleLineText = "";
    private static String bubbleLineKind = "";
    private static double bubbleLineTs;
    private static long bubbleExchangeAt;
    private static boolean bubbleUnsolicited;
    private static Runnable bubbleIdleTask;
    private static Runnable bubblePoll;
    private static int bubblePollGeneration;

    // The face's long-press menu is the same shared spec the web and desktop
    // Jawns read; this is only a native renderer for it.
    private static ListeningView listeningRing;
    // The rig's transparent padding around the painted figure, as fractions
    // of the window (left, top, right, bottom), reported by the overlay page
    // (bridge.inset). The face clamps by the visible figure, so the box and
    // the listening ring may hang off the screen edge while the character
    // stands right at it.
    private static float insetLeft;
    private static float insetTop;
    private static float insetRight;
    private static float insetBottom;
    private static WindowManager.LayoutParams listeningParams;
    private static boolean listeningHearing;
    private static boolean listeningUnderstood;
    private static String companionStatus = "active";
    private static View contextMenu;
    private static WindowManager.LayoutParams contextMenuParams;
    private static boolean contextMenuListening;
    private static String contextMenuStatus = "active";
    private static String contextMenuSize = "medium";
    private static String contextMenuSurface = "webui";
    /* This machine's chosen surface, kept in step with the shared setting.
       Adaptive hides the native window while the manager page is focused and
       brings it back when that window loses focus. */
    private static String surface = "desktop";
    private static String contextMenuCharacter = "jawn";
    private static final String FALLBACK_MENU =
        "{\"ok\":1,\"listening\":0,\"surface\":\"webui\",\"groups\":["
        + "{\"head\":\"Activity\",\"items\":["
        + "{\"id\":\"status:active\",\"label\":\"Active\",\"kind\":\"radio\"},"
        + "{\"id\":\"status:calm\",\"label\":\"Calm\",\"kind\":\"radio\"},"
        + "{\"id\":\"status:idle\",\"label\":\"Idle\",\"kind\":\"radio\"}]},"
        + "{\"head\":\"Size\",\"items\":["
        + "{\"id\":\"size:small\",\"label\":\"Small\",\"kind\":\"radio\"},"
        + "{\"id\":\"size:medium\",\"label\":\"Medium\",\"kind\":\"radio\"},"
        + "{\"id\":\"size:large\",\"label\":\"Large\",\"kind\":\"radio\"},"
        + "{\"id\":\"size:xl\",\"label\":\"Extra large\",\"kind\":\"radio\"},"
        + "{\"id\":\"size:gigantic\",\"label\":\"Gigantic\",\"kind\":\"radio\"},"
        + "{\"id\":\"size:humungous\",\"label\":\"Humungous\",\"kind\":\"radio\"}]},"
        + "{\"head\":\"Jawn\",\"items\":["
        + "{\"id\":\"surface:webui\",\"label\":\"WebUI Jawn\",\"kind\":\"radio\"},"
        + "{\"id\":\"surface:desktop\",\"label\":\"Desktop overlay\",\"kind\":\"radio\"},"
        + "{\"id\":\"surface:adaptive\",\"label\":\"Adaptive\",\"kind\":\"radio\"}]},"
        + "{\"head\":\"Position\",\"items\":["
        + "{\"id\":\"position:pin\",\"label\":\"Set as number 1 position\",\"kind\":\"radio\"}]},"
        + "{\"head\":null,\"items\":["
        + "{\"id\":\"outfit:next\",\"label\":\"Change outfit\",\"kind\":\"item\"},"
        + "{\"id\":\"listen:toggle\",\"label\":\"Start listening\",\"kind\":\"item\"},"
        + "{\"id\":\"chat:open\",\"label\":\"Chat\",\"kind\":\"item\"},"
        + "{\"id\":\"open:webui\",\"label\":\"Open WebUI\",\"kind\":\"item\"},"
        + "{\"id\":\"open:desktop\",\"label\":\"Open Desktop\",\"kind\":\"item\"},"
        + "{\"id\":\"quit:jawn\",\"label\":\"Quit the floating Jawn\",\"kind\":\"item\"}]}]}";

    private JawnCompanionOverlay() {}

    /* The activity's insets listener goes quiet once the WebView owns the
       IME (on-device the reports stop at launch), so the dodge is also
       driven by polling the metrics/bubble IME heights and forwarding
       changes. Runs only while the face is shown. */
    private static int lastPolledIme = -1;
    private static int lastAnimIme;
    /** A closing IME animation ended: the keyboard was dismissed (chevron
     *  or back) while the field keeps focus, so the poll's IMM estimate
     *  must not re-dodge him until the keyboard next opens. */
    private static volatile boolean imeDismissed;
    /** The standing dismissal was learned by a focus probe seeing no field
     *  focused. Only such a dismissal may be rearmed by a later probe
     *  seeing a field focused again (a new episode); a dismissal learned
     *  with the field still focused (back/chevron, frame) must stick until
     *  a real opening signal, or the estimate resurrects the zone. */
    private static volatile boolean dismissedByFocusGone;
    /** The poll's visible-display-frame source has proved it can see the
     *  keyboard on this device (the frame shrank for it at least once). */
    private static boolean pollSawFrameUp;
    /** A focus-probe reply from the manager page is still in flight. */
    private static boolean pollFocusQueryPending;
    private static long pollFocusQueryAt;

    /* IME animation progress on the manager decor view. Chromium claims
       this callback for itself, so the poll re-arms it every beat; the
       end of an animation forwards by direction: still opening (last
       progress high) keeps the height, closing (progress fell to zero)
       forwards 0 and the face restores. */
    private static final android.view.WindowInsetsAnimation.Callback imeAnimCallback =
        new android.view.WindowInsetsAnimation.Callback(
            android.view.WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
            @Override
            public android.view.WindowInsets onProgress(
                    android.view.WindowInsets insets,
                    java.util.List<android.view.WindowInsetsAnimation> running) {
                int v = 0;
                try {
                    v = insets.getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.ime()).bottom;
                } catch (Throwable ignored) {
                    try {
                        if (insets.isVisible(android.view.WindowInsets.Type.ime())) {
                            v = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                        }
                    } catch (Throwable ignored2) { }
                }
                lastAnimIme = v;
                if (v > 50) { imeDismissed = false; dismissedByFocusGone = false; }
                onManagerIme(v);
                return insets;
            }

            @Override
            public void onEnd(android.view.WindowInsetsAnimation animation) {
                if (lastAnimIme < 50) { imeDismissed = true; dismissedByFocusGone = false; }
                onManagerIme(lastAnimIme < 50 ? 0 : lastAnimIme);
            }
        };

    private static void armImeAnimCallback() {
        if (android.os.Build.VERSION.SDK_INT < 30 || managerPage == null) { return; }
        try {
            View root = managerPage.getRootView();
            if (root != null) { root.setWindowInsetsAnimationCallback(imeAnimCallback); }
        } catch (Throwable ignored) { }
    }
    private static final Runnable imePoll = new Runnable() {
        @Override public void run() {
            if (web == null || app == null) { return; }
            /* Sources only — never managerImeBottom itself: including the
               last forwarded value would make the estimate sticky at the
               dodged height, so closing the keyboard could never bring
               the computed IME back to 0 and the restore would never fire. */
            int ime = Math.max(bubbleImeHeight, imeHeightPx(app));
            /* Whether any source that can actually see the keyboard reports
               it up. The focused-field estimate below is the only source
               that is not authoritative, and it must never resurrect the
               keyboard zone once the seeing sources report clear (that
               resurrection undid every restore within a beat). */
            boolean authoritativeUp = ime > 0;
            /* Last resort, and the one that works under the WebView: with
               adjustResize the activity's visible display frame shrinks by
               the keyboard height even when no insets dispatch arrives. */
            try {
                if (managerPage != null && managerPage.getRootView() != null) {
                    android.graphics.Rect vr = new android.graphics.Rect();
                    managerPage.getRootView().getWindowVisibleDisplayFrame(vr);
                    int fromFrame = display(app)[1] - vr.bottom;
                    if (fromFrame > dp(app, 50)) {
                        pollSawFrameUp = true;
                        authoritativeUp = true;
                        ime = Math.max(ime, fromFrame);
                    }
                }
            } catch (Throwable ignored) { }
            try {
                if (managerPage != null && managerPage.getRootView() != null
                        && android.os.Build.VERSION.SDK_INT >= 30) {
                    android.view.WindowInsets ri =
                        managerPage.getRootView().getRootWindowInsets();
                    if (ri != null && ri.isVisible(android.view.WindowInsets.Type.ime())) {
                        authoritativeUp = true;
                        ime = Math.max(ime,
                            ri.getInsets(android.view.WindowInsets.Type.ime()).bottom);
                    }
                }
            } catch (Throwable ignored) { }
            /* From the activity's own context the current window metrics
               carry the IME insets; from this service context they do not. */
            try {
                if (managerPage != null && android.os.Build.VERSION.SDK_INT >= 30) {
                    Context actx = managerPage.getContext();
                    WindowManager awm = (WindowManager) actx.getSystemService(
                        Context.WINDOW_SERVICE);
                    android.view.WindowInsets ai =
                        awm.getCurrentWindowMetrics().getWindowInsets();
                    if (ai != null) {
                        if (ai.isVisible(android.view.WindowInsets.Type.ime())) {
                            authoritativeUp = true;
                            ime = Math.max(ime,
                                ai.getInsets(android.view.WindowInsets.Type.ime()).bottom);
                        }
                        /* No insets source reports the keyboard on this
                           device (WebView + edge-to-edge): the one signal
                           that works is the IMM being active for the page
                           (a text field is focused). With no hardware
                           keyboard that means the soft keyboard is up;
                           dodge clear of an estimated keyboard zone (the
                           bottom two-fifths) until focus leaves. */
                        try {
                            android.view.inputmethod.InputMethodManager imm =
                                (android.view.inputmethod.InputMethodManager) actx.getSystemService(
                                    Context.INPUT_METHOD_SERVICE);
                            android.content.res.Configuration cfg =
                                actx.getResources().getConfiguration();
                            boolean softOnly = cfg.keyboard == android.content.res.Configuration.KEYBOARD_NOKEYS
                                || cfg.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES;
                            /* A dismissed keyboard (chevron/back) leaves the
                               IMM active for the field; the input view's
                               own visibility is the gate when reflection
                               can read it, else active implies shown. */
                            boolean inputShown = true;
                            try {
                                Object iv = inputViewOf(imm);
                                if (iv instanceof View) {
                                    inputShown = ((View) iv).isShown();
                                }
                            } catch (Throwable ignored) { }
                            if (softOnly && imm != null && inputShown
                                    && imm.isActive(managerPage)) {
                                if (!imeDismissed) {
                                    /* The frame source has seen this keyboard
                                       up and now reports the glass whole while
                                       every seeing source is clear: the keys
                                       are gone (back/chevron dismissal leaves
                                       the field focused, so the estimate alone
                                       would resurrect the zone and undo the
                                       restore). Only ever an undodge: gated on
                                       a dodge already in flight, so it can
                                       never suppress the estimate before the
                                       first dodge of an episode. */
                                    if (!authoritativeUp && pollSawFrameUp
                                            && facePreImeY != null) {
                                        imeDismissed = true;
                                        dismissedByFocusGone = false;
                                    } else {
                                        ime = Math.max(ime, Math.round(display(app)[1] * 0.40f));
                                    }
                                }
                            } else {
                                imeDismissed = false;
                                dismissedByFocusGone = false;
                                pollSawFrameUp = false;
                            }
                        } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable t) {
                try { JawnLog.append("companion ime-poll: err " + t); } catch (Throwable ignored) { }
            }
            /* WebUI parity: its undodge keys on focus leaving the field
               (thejawnCompanionUndodgeKeyboard), not on an IME height.
               While he stands dodged on the estimate alone, probe the page:
               no visible text field focused means the keyboard episode is
               over even if no seeing source ever reported it. */
            /* A probe reply that never lands must not wedge the probe (or
               the rearm below) for the rest of the session. */
            if (pollFocusQueryPending
                    && android.os.SystemClock.uptimeMillis() - pollFocusQueryAt >= 3000L) {
                pollFocusQueryPending = false;
            }
            boolean probeBusy = pollFocusQueryPending;
            if (ime > 0 && !authoritativeUp && facePreImeY != null
                    && !imeDodgeSuppressed && !probeBusy
                    && managerPage != null) {
                probeFocusedFieldGone();
            }
            /* Rearm: a focus-gone dismissal from an earlier episode must
               not suppress every later dodge. While it stands and no dodge
               is in flight, probe for a newly focused field. */
            else if (imeDismissed && dismissedByFocusGone
                    && facePreImeY == null && !probeBusy
                    && managerPage != null) {
                probeFocusedField(true);
            }
            /* Re-arming the decor animation callback every idle beat churns
               insets dispatches (and heat); only arm while a keyboard
               transition is plausible (estimate up or just fallen). */
            if (ime > 0 || lastPolledIme > 0) { armImeAnimCallback(); }
            if (ime != lastPolledIme) {
                lastPolledIme = ime;
                onManagerIme(ime);
            }
            else if (ime == 0 && facePreImeY != null && !imeDodgeSuppressed) {
                /* Belt and braces: a dodge left in flight (its restore beat
                   raced a drag) would block automatic moves indefinitely. */
                onManagerIme(0);
            }
            /* Idle beats back off: while no keyboard is up there is nothing
               to react to quickly, and an 800ms forever-poll is heat for
               no benefit. A believed-open keyboard keeps the fast cadence
               so the restore lands promptly. */
            ui.postDelayed(this, ime > 0 ? 800L : 2500L);
        }
    };

    private static java.lang.reflect.Field inputViewField;
    private static boolean inputViewFieldTried;

    private static Object inputViewOf(Object imm) {
        try {
            if (!inputViewFieldTried) {
                inputViewFieldTried = true;
                try {
                    inputViewField = imm.getClass().getDeclaredField("mInputView");
                    inputViewField.setAccessible(true);
                } catch (Throwable ignored) { inputViewField = null; }
            }
            return inputViewField != null ? inputViewField.get(imm) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void startImePoll() {
        lastPolledIme = -1;
        ui.removeCallbacks(imePoll);
        ui.postDelayed(imePoll, 800);
    }

    private static void stopImePoll() {
        ui.removeCallbacks(imePoll);
        lastPolledIme = -1;
    }

    /** The manager page whose windows the overlay steps around. */
    public static void attachManager(WebView page) {
        managerPage = page;
        noteManagerGeometry();
        /* The WebView gets its own IME animation callback: Chromium takes
           the decorView's for itself, but a callback on the WebView still
           receives the keyboard animation progress on-device. */
        if (page != null && android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                page.setWindowInsetsAnimationCallback(
                    new android.view.WindowInsetsAnimation.Callback(
                        android.view.WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
                        @Override
                        public android.view.WindowInsets onProgress(
                                android.view.WindowInsets insets,
                                java.util.List<android.view.WindowInsetsAnimation> running) {
                            try {
                                boolean vis = insets.isVisible(android.view.WindowInsets.Type.ime());
                                int raw = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                                int ign = -1;
                                try {
                                    ign = insets.getInsetsIgnoringVisibility(
                                        android.view.WindowInsets.Type.ime()).bottom;
                                } catch (Throwable ignored) { }
                                if (raw > 50) { imeDismissed = false; dismissedByFocusGone = false; }
                                onManagerIme(vis ? raw : Math.max(0, ign));
                            } catch (Throwable ignored) { }
                            return insets;
                        }

                        @Override
                        public void onEnd(android.view.WindowInsetsAnimation animation) {
                            try {
                                android.view.WindowInsets end = page.getRootWindowInsets();
                                int ime = 0;
                                if (end != null
                                        && end.isVisible(android.view.WindowInsets.Type.ime())) {
                                    ime = end.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                                }
                                /* Mirror the decor callback: a closing
                                   animation that ran to zero is a dismissal
                                   (chevron/back), so the poll's focused-field
                                   estimate must not resurrect the keyboard
                                   zone over a field that keeps focus. */
                                if (ime < 50) { imeDismissed = true; dismissedByFocusGone = false; }
                                onManagerIme(ime);
                            } catch (Throwable ignored) { }
                        }
                    });
            } catch (Throwable ignored) { }
        }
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
        String status = "";
        try {
            status = new JSONObject(json).optString("status", "");
        } catch (Throwable ignored) { }
        final String nextStatus = status;
        ui.post(new Runnable() {
            @Override public void run() {
                if (!nextStatus.isEmpty()) { setCompanionStatus(nextStatus); }
                WebView page = web;
                if (page == null) { return; }
                noteManagerGeometry();
                applyStoredLayout(page);
            }
        });
    }

    /** The Activity level (Active, Calm, Idle) the ring draws with: only
     *  Active pulses it; Calm and Idle keep the ring solid. */
    private static void setCompanionStatus(String status) {
        String next = (status == null) ? "" : status.trim();
        if (!"active".equals(next) && !"calm".equals(next) && !"idle".equals(next)) {
            next = "active";
        }
        if (next.equals(companionStatus)) { return; }
        companionStatus = next;
        if (listeningRing != null) {
            listeningRing.setActive("active".equals(companionStatus));
        }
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
                    startBubblePoll();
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
                            // Now the page has a session: the native HTTP client
                            // can mint the cookie the greeting reading needs.
                            refreshCompanionGreetings(application);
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
                    manualAt = prefs.getLong("manual_at", 0L);
                    if (savedX != Integer.MIN_VALUE) {
                        manualX = savedX;
                        manualY = savedY;
                    }
                    clamp(lp, application);
                    params = lp;

                    window.addView(view, lp);
                    web = view;
                    resetBubbleBaseline();
                    startBubblePoll();
                    startImePoll();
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
                if (app != null) { phoneListenStop(); }
                voiceRequested = false;
                voiceListening = false;
                voiceFallback = false;
                voiceConverse = false;
                hideListeningRing();
                stopBubblePoll();
                hideBubble();
                hidePanel();
                if (web != null && window != null) {
                    try { window.removeView(web); } catch (Throwable ignored) { }
                }
                if (web != null) {
                    try { web.destroy(); } catch (Throwable ignored) { }
                }
                stopImePoll();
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
        int minX = -Math.round(insetLeft * lp.width);
        int minY = -Math.round(insetTop * lp.height);
        lp.x = Math.max(minX, Math.min(lp.x, whole[0] - lp.width + Math.round(insetRight * lp.width)));
        /* The soft keyboard owns the foot of the glass while it is up: the
           face never clamps down onto the keys — except under the person's
           own finger. A drag owns the placement, so the bottom band (his
           usual bottom-right spot) stays reachable while the keys are up
           instead of being fenced off until they close. */
        int ime = draggingNow ? 0 : Math.max(managerImeBottom, imeHeightPx(context));
        int floor = whole[1] - ime - lp.height + Math.round(insetBottom * lp.height);
        if (ime > 0) { floor = Math.min(floor, whole[1] - ime - lp.height - dp(context, 8)); }
        lp.y = Math.max(minY, Math.min(lp.y, floor));
    }

    private static float insetFrac(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) { return 0f; }
        return Math.max(0f, Math.min(0.5f, v));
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
        if (bubble != null) { schedulePlaceBubble(); }
    }

    private static void remember(Context context, WindowManager.LayoutParams lp, long manual) {
        /* A deliberate drop is his spot now, keyboard dodge or not. While
           the keyboard is up that also means the next poll beat must not
           dodge him back up out of the spot just chosen. */
        facePreImeY = null;
        if (Math.max(managerImeBottom, imeHeightPx(context)) > 0) {
            imeDodgeSuppressed = true;
        }
        manualUntil = manual;
        manualAt = manual > 0 ? System.currentTimeMillis() : 0L;
        manualX = lp.x;
        manualY = lp.y;
        prefs(context).edit()
            .putInt("x", lp.x)
            .putInt("y", lp.y)
            .putLong("manual_until", manualUntil)
            .putLong("manual_at", manualAt)
            .apply();
    }

    // ---- the page's side ----

    /** window.JawnCompanion: geometry and commands from the overlay page. */
    private static final class Bridge {

        @JavascriptInterface
        public void inset(final float left, final float top,
                          final float right, final float bottom) {
            ui.post(new Runnable() {
                @Override public void run() {
                    insetLeft = insetFrac(left);
                    insetTop = insetFrac(top);
                    insetRight = insetFrac(right);
                    insetBottom = insetFrac(bottom);
                    if (params != null && app != null) {
                        clamp(params, app);
                        update();
                    }
                }
            });
        }

        @JavascriptInterface
        public void greetings(final String json) {
            // The page has the session the native client may not: cache the
            // server's greeting pools so the first bubble tap uses them.
            try {
                JSONObject pools = new JSONObject(json == null ? "{}" : json);
                if (pools.length() > 0) {
                    companionGreetings = pools;
                    JawnLog.append("companion greetings: bridge pools");
                }
            } catch (Throwable ignored) { }
        }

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
                    /* A drag in flight owns the placement: an automatic
                       move must not fight the person's finger. */
                    if (draggingNow) { return; }
                    /* While the keyboard dodge is in flight he stays put
                       (the dodge owns the Y), and just after a restore the
                       restored spot holds briefly before the avoid pass
                       may claim him again. */
                    if (facePreImeY != null) { return; }
                    if (System.currentTimeMillis() < imeRestoreHoldUntil) { return; }
                    int targetX = px;
                    int targetY = py;
                    int[] whole = display(app);
                    targetX = Math.max(-Math.round(insetLeft * params.width),
                        Math.min(targetX, whole[0] - params.width + Math.round(insetRight * params.width)));
                    targetY = Math.max(-Math.round(insetTop * params.height),
                        Math.min(targetY, whole[1] - params.height + Math.round(insetBottom * params.height)));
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

        /** Jump the window to a spot at once, with no glide. The page uses this
            at the middle of a relocation transition, after its face has played
            the outgoing half at the old spot. */
        @JavascriptInterface
        public void placeAt(final float x, final float y) {
            final int px = app == null ? 0 : dp(app, x);
            final int py = app == null ? 0 : dp(app, y);
            ui.post(new Runnable() {
                @Override public void run() {
                    if (web == null || params == null || app == null) { return; }
                    if (draggingNow) { return; }
                    if (facePreImeY != null) { return; }
                    if (System.currentTimeMillis() < imeRestoreHoldUntil) { return; }
                    int[] whole = display(app);
                    int targetX = Math.max(-Math.round(insetLeft * params.width),
                        Math.min(px, whole[0] - params.width + Math.round(insetRight * params.width)));
                    int targetY = Math.max(-Math.round(insetTop * params.height),
                        Math.min(py, whole[1] - params.height + Math.round(insetBottom * params.height)));
                    if (moveAnimator != null) {
                        try { moveAnimator.cancel(); } catch (Throwable ignored) { }
                    }
                    params.x = targetX;
                    params.y = targetY;
                    update();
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
                out.put("insetLeft", insetLeft * params.width / density);
                out.put("insetTop", insetTop * params.height / density);
                out.put("insetRight", insetRight * params.width / density);
                out.put("insetBottom", insetBottom * params.height / density);
                out.put("screenWidth", screen[0] / density);
                out.put("screenHeight", screen[1] / density);
                out.put("originX", managerOriginX / density);
                out.put("originY", managerOriginY / density);
                long nowMs = System.currentTimeMillis();
                out.put("manual", nowMs < manualUntil);
                /* The manual spot itself, for the overlay page's ranking:
                   coordinates are screen CSS pixels (the window origin in
                   dp), the timestamps let the page rank this choice
                   against its own manual spot by recency. */
                if (nowMs < manualUntil && manualAt > 0
                        && manualX != Integer.MIN_VALUE) {
                    out.put("manualX", manualX / density);
                    out.put("manualY", manualY / density);
                    out.put("manualUntilMs", manualUntil);
                    out.put("manualAtMs", manualAt);
                }
                out.put("dragging", draggingNow);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void listening(final boolean on) {
            ui.post(() -> showListeningRing(on));
        }

        @JavascriptInterface
        public void hearing(final boolean on) {
            ui.post(() -> setListeningHearing(on));
        }

        @JavascriptInterface
        public void understood(final boolean on) {
            ui.post(() -> setListeningUnderstood(on));
        }

        @JavascriptInterface
        public void status(final String value) {
            ui.post(() -> setCompanionStatus(value));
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
                    setListeningHearing(false);
                    setListeningUnderstood(false);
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

    // ---- the circled-area look -------------------------------------------
    /* While the face is dragged the pointer trail is watched for a circle:
       cumulative heading change is the sweep. At 90 degrees a glass-wide
       drawing layer shows the trail and the fitted circle; at 330 degrees
       net sweep the circle is complete and its bounding box is captured
       from the manager page underneath. Mirrors the WebUI companion's
       thejawnCompanionCircle* and the GTK widget's tracker. */

    private static final double CIRCLE_START_DEG = 90.0;
    private static final double CIRCLE_COMPLETE_DEG = 330.0;
    /** Closing the loop counts too: a coarse trail undershoots the heading
     *  sweep, so returning near the start after this much sweep completes. */
    private static final double CIRCLE_CLOSE_DEG = 270.0;
    /** Backtracking cancels: once green, unwinding this much sweep against
     *  the peak turns the circle yellow again and release is a plain drop. */
    private static final double CIRCLE_CANCEL_DEG = 45.0;
    /** Both box sides must reach this (dp ~ CSS px) before a circle counts
     *  as readable enough to snapshot. */
    private static final float CIRCLE_MIN_SPAN_DP = 100f;

    private static CircleView circleView;

    private static final class CircleView extends View {
        private List<float[]> points = new ArrayList<>();
        private float[] fit;
        private boolean complete;
        CircleView(Context context) { super(context); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(complete ? 0xFF35D461 : 0xFFFBEA00);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, dp(getContext(), 3)));
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            if (points.size() >= 2) {
                Path path = new Path();
                path.moveTo(points.get(0)[0], points.get(0)[1]);
                for (int i = 1; i < points.size(); i++) {
                    path.lineTo(points.get(i)[0], points.get(i)[1]);
                }
                canvas.drawPath(path, paint);
            }
            String shape = complete ? circleClassify(points) : null;
            if (shape != null && points.size() >= 2) {
                float mnX = Float.MAX_VALUE, mxX = -Float.MAX_VALUE;
                float mnY = Float.MAX_VALUE, mxY = -Float.MAX_VALUE;
                for (float[] pt : points) {
                    mnX = Math.min(mnX, pt[0]); mxX = Math.max(mxX, pt[0]);
                    mnY = Math.min(mnY, pt[1]); mxY = Math.max(mxY, pt[1]);
                }
                paint.setPathEffect(new DashPathEffect(
                    new float[]{dp(getContext(), 10), dp(getContext(), 7)}, 0));
                if ("square".equals(shape) || "rectangle".equals(shape)) {
                    canvas.drawRect(mnX, mnY, mxX, mxY, paint);
                } else {
                    canvas.drawOval(mnX, mnY, mxX, mxY, paint);
                }
                paint.setPathEffect(null);
            } else if (fit != null) {
                paint.setPathEffect(new DashPathEffect(
                    new float[]{dp(getContext(), 10), dp(getContext(), 7)}, 0));
                canvas.drawCircle(fit[0], fit[1], fit[2], paint);
                paint.setPathEffect(null);
            }
        }
    }

    private static void showCircleOverlay(List<float[]> points, boolean complete) {
        if (app == null || window == null) { return; }
        try {
            if (circleView == null) {
                circleView = new CircleView(app);
                circleView.setBackgroundColor(Color.TRANSPARENT);
                int[] whole = display(app);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    whole[0], whole[1],
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.x = 0;
                lp.y = 0;
                window.addView(circleView, lp);
            }
            else {
                circleView.setVisibility(View.VISIBLE);
            }
            circleView.points = points;
            circleView.complete = complete;
            circleView.fit = circleFit(points);
            circleView.invalidate();
        } catch (Throwable ignored) { }
    }

    private static void hideCircleOverlay() {
        try {
            if (circleView != null) {
                circleView.setVisibility(View.GONE);
            }
        } catch (Throwable ignored) { }
    }

    /** Algebraic (Kasa) circle fit over the trail: {cx, cy, r} or null. */
    private static float[] circleFit(List<float[]> points) {
        int n = points == null ? 0 : points.size();
        if (n < 8) { return null; }
        double sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0, sz = 0, sxz = 0, syz = 0;
        for (float[] pt : points) {
            double x = pt[0], y = pt[1], z = x * x + y * y;
            sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y;
            sz += z; sxz += x * z; syz += y * z;
        }
        double[][] a = {{sxx, sxy, sx, sxz}, {sxy, syy, sy, syz}, {sx, sy, n, sz}};
        for (int i = 0; i < 3; i++) {
            int piv = i;
            for (int r = i + 1; r < 3; r++) {
                if (Math.abs(a[r][i]) > Math.abs(a[piv][i])) { piv = r; }
            }
            if (Math.abs(a[piv][i]) < 1e-9) { return null; }
            double[] tmp = a[i]; a[i] = a[piv]; a[piv] = tmp;
            double div = a[i][i];
            for (int j = i; j < 4; j++) { a[i][j] /= div; }
            for (int r = 0; r < 3; r++) {
                if (r == i) { continue; }
                double f = a[r][i];
                for (int j = i; j < 4; j++) { a[r][j] -= f * a[i][j]; }
            }
        }
        double cx = a[0][3] / 2, cy = a[1][3] / 2;
        double radSq = a[2][3] + (a[0][3] * a[0][3] + a[1][3] * a[1][3]) / 4;
        if (!(radSq > 0)) { return null; }
        return new float[]{(float) cx, (float) cy, (float) Math.sqrt(radSq)};
    }

    /** What closed shape the trail drew: "circle", "ellipse", "square" or
     *  "rectangle", or null. Mirrors thejawnCompanionShapeClassify in the
     *  WebUI companion and circle_classify in the GTK widget. */
    private static String circleClassify(List<float[]> points) {
        if (points == null || points.size() < 12) { return null; }
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] pt : points) {
            minX = Math.min(minX, pt[0]); maxX = Math.max(maxX, pt[0]);
            minY = Math.min(minY, pt[1]); maxY = Math.max(maxY, pt[1]);
        }
        float w = maxX - minX, h = maxY - minY;
        if (w < 1 || h < 1) { return null; }
        float cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
        /* Mean distance to the ideal rectangle perimeter versus the ideal
           ellipse, closer ideal wins: tolerant of wobble and rounded
           corners, unlike a strict fit. Mirrors the WebUI/GTK classifiers. */
        float[][] edges = {{minX, minY, maxX, minY}, {maxX, minY, maxX, maxY},
            {maxX, maxY, minX, maxY}, {minX, maxY, minX, minY}};
        double dRect = 0, dEllipse = 0;
        for (float[] pt : points) {
            double best = Double.MAX_VALUE;
            for (float[] e : edges) {
                double vx = e[2] - e[0], vy = e[3] - e[1];
                double lenSq = vx * vx + vy * vy;
                double t = lenSq > 0
                    ? ((pt[0] - e[0]) * vx + (pt[1] - e[1]) * vy) / lenSq : 0;
                t = Math.max(0, Math.min(1, t));
                double d = Math.hypot(pt[0] - (e[0] + t * vx),
                                      pt[1] - (e[1] + t * vy));
                if (d < best) { best = d; }
            }
            dRect += best;
            double nx = (pt[0] - cx) / (w / 2), ny = (pt[1] - cy) / (h / 2);
            double s = Math.hypot(nx, ny);
            if (s > 1e-9) {
                dEllipse += Math.hypot(pt[0] - (cx + (pt[0] - cx) / s),
                                       pt[1] - (cy + (pt[1] - cy) / s));
            }
        }
        dRect /= points.size();
        dEllipse /= points.size();
        double aspect = (double) w / h;
        boolean squareish = aspect >= 0.82 && aspect <= 1.22;
        if (dRect <= dEllipse) {
            return squareish ? "square" : "rectangle";
        }
        return squareish ? "circle" : "ellipse";
    }

    /** Capture the manager page under the completed circle's box, as
     *  base64 PNG for the look route. The box arrives in raw screen pixels;
     *  the manager page's origin translates it into page pixels. */
    private static String circleSnapshotBase64(
            float minX, float minY, float maxX, float maxY,
            List<float[]> trail) {
        WebView page = managerPage;
        if (page == null || page.getWidth() < 2 || page.getHeight() < 2) { return null; }
        int prevLayer = page.getLayerType();
        try {
            noteManagerGeometry();
            page.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            Bitmap bmp = Bitmap.createBitmap(page.getWidth(), page.getHeight(),
                Bitmap.Config.ARGB_8888);
            page.draw(new Canvas(bmp));
            /* Restore the page's own layer type at once: leaving it in
               SOFTWARE after the snapshot draw blanked the page's
               hardware canvases (the wallpaper) until reload. */
            page.setLayerType(prevLayer, null);
            /* Nudge the page to repaint its backdrop canvases after the
               off-screen draw, in case any texture was lost anyway. */
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (managerPage != null) {
                            managerPage.evaluateJavascript(
                                "window.backgroundPrinterRefresh&&window.backgroundPrinterRefresh();", null);
                        }
                    } catch (Throwable ignored) { }
                }
            }, 350);
            float density = 1f;
            try { density = app != null ? app.getResources().getDisplayMetrics().density : 1f; }
            catch (Throwable ignored) {}
            float pad = JawnThejawn.circlePadPx(density);
            float[] box = JawnThejawn.padBox(minX, minY, maxX, maxY, pad);
            int x = Math.max(0, Math.min(bmp.getWidth() - 1,
                Math.round(box[0] - managerOriginX)));
            int y = Math.max(0, Math.min(bmp.getHeight() - 1,
                Math.round(box[1] - managerOriginY)));
            int right = Math.max(x + 1, Math.min(bmp.getWidth(),
                Math.round(box[2] - managerOriginX)));
            int bottom = Math.max(y + 1, Math.min(bmp.getHeight(),
                Math.round(box[3] - managerOriginY)));
            int w = Math.max(1, right - x);
            int h = Math.max(1, bottom - y);
            Bitmap crop = Bitmap.createBitmap(bmp, x, y, w, h);
            /* Black out everything outside the drawn outline: the path is
               the full crop rect plus the trail polygon, filled even-odd,
               so only the inside of the shape the person drew survives. */
            if (trail != null && trail.size() >= 3) {
                float[] flat = new float[trail.size() * 2];
                for (int i = 0; i < trail.size(); i++) {
                    flat[i * 2] = trail.get(i)[0];
                    flat[i * 2 + 1] = trail.get(i)[1];
                }
                float[] paddedTrail = JawnThejawn.padTrail(flat, minX, minY,
                    maxX, maxY, pad);
                Bitmap mutable = crop.copy(Bitmap.Config.ARGB_8888, true);
                if (mutable != null && mutable != crop) {
                    crop.recycle();
                    crop = mutable;
                }
                Canvas mc = new Canvas(crop);
                Path maskPath = new Path();
                maskPath.setFillType(Path.FillType.EVEN_ODD);
                maskPath.addRect(0, 0, crop.getWidth(), crop.getHeight(),
                    Path.Direction.CW);
                Path outline = new Path();
                for (int i = 0; i + 1 < paddedTrail.length; i += 2) {
                    float px = paddedTrail[i] - managerOriginX - x;
                    float py = paddedTrail[i + 1] - managerOriginY - y;
                    if (i == 0) { outline.moveTo(px, py); }
                    else { outline.lineTo(px, py); }
                }
                outline.close();
                maskPath.addPath(outline);
                Paint black = new Paint();
                black.setColor(Color.BLACK);
                black.setStyle(Paint.Style.FILL);
                mc.drawPath(maskPath, black);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            crop.compress(Bitmap.CompressFormat.PNG, 100, out);
            if (crop != bmp) { crop.recycle(); }
            bmp.recycle();
            byte[] bytes = out.toByteArray();
            return bytes.length > 0 ? Base64.encodeToString(bytes, Base64.NO_WRAP) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JSONObject parseJsonObject(String raw) {
        if (raw == null) { return null; }
        try { return new JSONObject(raw); }
        catch (Throwable ignored) { return null; }
    }

    private static boolean okJson(JSONObject json) {
        if (json == null) { return false; }
        return json.optInt("ok", 0) == 1 || json.optBoolean("ok", false);
    }

    /** Play an answer through the house voice, the same way the WebUI does. */
    private static void speakAnswer(final Context context, String text) {
        final String spoken = JawnThejawn.truncate(text == null ? "" : text.trim(), 800);
        if (context == null || spoken.isEmpty()) { return; }
        new Thread(() -> managerPost(context, "/manager/assistant/say",
            "text=" + JawnThejawn.urlEncode(spoken) + "&kind=answer"),
            "jawn-thejawn-speak").start();
    }

    private static void showCapturedFailure(final Context context, final String message) {
        final Context application = context == null ? app : context.getApplicationContext();
        if (application == null) { return; }
        app = application;
        show(application);
        final String said = message == null || message.trim().isEmpty()
            ? T("I could not look at that just now.") : message.trim();
        ui.post(() -> {
            if (window == null) { return; }
            clearBubbleCapture();
            clearBubbleContext();
            if (bubble == null) { buildBubble(false); }
            if (bubble == null) { return; }
            bubbleTextValue = said;
            bubbleChatOpen = false;
            bubbleShownId = "";
            bubbleVerdictId = "";
            bubbleUnsolicited = false;
            cancelBubbleIdle();
            paintBubble();
        });
    }

    /** Show a completed capture in the bubble with the five action chips.
     *  The conversation pair/thread are deliberately untouched. */
    private static void showCapturedBubble(final Context context, final String kind,
            final String text, final String image, final String shape,
            final String mime, final String note) {
        final Context application = context == null ? app : context.getApplicationContext();
        if (application == null) { return; }
        app = application;
        show(application);
        ui.post(() -> {
            if (window == null) { return; }
            bubbleCaptureActive = true;
            bubbleCaptureKind = kind == null ? "" : kind;
            bubbleCaptureText = text == null ? "" : text;
            bubbleCaptureImage = image == null ? "" : image;
            bubbleCaptureShape = shape == null ? "" : shape;
            bubbleCaptureMime = mime == null || mime.isEmpty() ? "image/png" : mime;
            bubbleContextActive = false;
            bubbleContextActions = null;
            bubbleShownId = "";
            bubbleVerdictId = "";
            bubbleUnsolicited = false;
            cancelBubbleIdle();
            bubbleGuideGeneration++;
            stopGuidePoll();
            bubbleBusy = false;
            String status = note == null ? "" : note.trim();
            if (status.isEmpty()) {
                status = T("Captured");
                if ("text".equals(bubbleCaptureKind) && !bubbleCaptureText.trim().isEmpty()) {
                    String words = bubbleCaptureText.replaceAll("\\s+", " ").trim();
                    if (words.length() > 160) { words = words.substring(0, 160) + "\u2026"; }
                    if (!words.isEmpty()) { status = T("Captured") + ": " + words; }
                }
            }
            bubbleTextValue = status;
            if (bubble == null) {
                buildBubble(false);
            }
            else {
                hideKeyboard(bubble);
                paintBubble();
            }
        });
    }

    private static void clearBubbleCapture() {
        bubbleCaptureActive = false;
        bubbleCaptureKind = "";
        bubbleCaptureText = "";
        bubbleCaptureImage = "";
        bubbleCaptureShape = "";
        bubbleCaptureMime = "image/png";
        bubbleShotSelectedApp = "";
        bubbleShotSettingText = false;
        bubbleShotGeneration++;
        if (bubbleShotDebounce != null) {
            ui.removeCallbacks(bubbleShotDebounce);
            bubbleShotDebounce = null;
        }
        if (bubbleShotPanel != null) { bubbleShotPanel.setVisibility(View.GONE); }
        if (bubbleShotSuggestions != null) { bubbleShotSuggestions.removeAllViews(); }
        if (bubbleShotApp != null) {
            bubbleShotSettingText = true;
            bubbleShotApp.setText("");
            bubbleShotSettingText = false;
        }
    }

    private static void postLookImageBase64(final Context context, final String local,
                                            final String shape) {
        if (context == null || local == null || local.trim().isEmpty()) { return; }
        final Context application = context.getApplicationContext();
        app = application;
        new Thread(() -> {
            String body = JawnThejawn.lookBody("capture", "", local, shape, null);
            String raw = managerRequest(application, "/manager/sound/wake/look", body, 120000);
            JSONObject json = parseJsonObject(raw);
            if (json != null && !okJson(json)) {
                showCapturedFailure(application,
                    json.optString("error", T("I could not look at that just now.")));
                return;
            }
            String image = local;
            String mime = "image/png";
            String capturedShape = shape;
            if (json != null) {
                JSONObject img = json.optJSONObject("image");
                if (img != null) {
                    String data = JawnThejawn.stripDataUri(img.optString("data", ""));
                    if (!data.isEmpty()) { image = data; }
                    String m = img.optString("mime", "");
                    if (!m.isEmpty()) { mime = m; }
                }
                String sh = json.optString("shape", "");
                if (!sh.isEmpty()) { capturedShape = sh; }
            }
            showCapturedBubble(application, "image", "", image, capturedShape, mime, "");
        }, "jawn-circle-capture-image").start();
    }

    /** Post an already-cropped bitmap as the capture image (op=capture, no
     *  model call) and open the bubble with action chips. Runs off the UI
     *  thread; takes ownership of the bitmap. */
    private static void postLookBitmap(final Bitmap crop, final String shape) {
        if (crop == null) {
            final Context context = app;
            if (context != null) {
                show(context);
                ui.post(() -> voiceNotice(T("I could not look at that just now.")));
            }
            return;
        }
        final Context context = app;
        new Thread(() -> {
            String local = null;
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (crop.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    byte[] bytes = out.toByteArray();
                    if (bytes.length > 0) {
                        local = Base64.encodeToString(bytes, Base64.NO_WRAP);
                    }
                }
            }
            catch (Throwable ignored) { }
            finally {
                try { crop.recycle(); } catch (Throwable ignored) { }
            }
            if (local == null) {
                showCapturedFailure(context, T("I could not look at that just now."));
                return;
            }
            postLookImageBase64(context, local, shape);
        }, "jawn-circle-capture-encode").start();
    }

    /** POST circled-region text with op=capture and open the bubble with the
     *  capture action chips. Returns true when the text was accepted. */
    public static boolean postLookText(Context context, String text, String shape) {
        if (context == null || text == null || text.trim().isEmpty()) { return false; }
        final Context application = context.getApplicationContext();
        app = application;
        show(context);
        final String trimmed = text.trim();
        new Thread(() -> {
            String body = JawnThejawn.lookBody("capture", trimmed, "", shape, null);
            String raw = managerRequest(application, "/manager/sound/wake/look", body, 120000);
            JSONObject json = parseJsonObject(raw);
            if (json != null && !okJson(json)) {
                showCapturedFailure(application,
                    json.optString("error", T("I could not look at that just now.")));
                return;
            }
            String captured = trimmed;
            String capturedShape = shape;
            if (json != null) {
                String t = json.optString("text", "");
                if (!t.trim().isEmpty()) { captured = t.trim(); }
                String sh = json.optString("shape", "");
                if (!sh.isEmpty()) { capturedShape = sh; }
            }
            showCapturedBubble(application, "text", captured, "", capturedShape, "", "");
        }, "jawn-circle-capture-text").start();
        return true;
    }

    /** Show the bubble and speak an already-parsed look answer. */
    public static void showLookAnswer(Context context, String answer) {
        if (context == null || answer == null) { return; }
        app = context.getApplicationContext();
        show(context);
        final String said = answer;
        ui.post(new Runnable() {
            @Override public void run() { voiceNotice(said); }
        });
    }

    /** A screenshot handed over by the system assistant (ACTION_ASSIST /
     *  VoiceInteractionSession): capture the whole frame. Takes ownership
     *  of the bitmap (recycled after posting). */
    public static void lookAtAssistScreenshot(Context context, Bitmap screenshot) {
        if (screenshot == null) { return; }
        app = context.getApplicationContext();
        show(context);
        postLookBitmap(screenshot, "screenshot");
    }

    /** A full-screen capture plus the circle drawn on it (raw screen px):
     *  crop to the box, black out everything outside the trail, and capture.
     *  Takes ownership of the full-frame bitmap. */
    public static void lookAtScreenCrop(Context context, Bitmap full,
                                        float minX, float minY, float maxX, float maxY,
                                        float[] trailFlat, String shape) {
        if (full == null) { postLookBitmap(null, shape); return; }
        try {
            app = context.getApplicationContext();
            show(context);
            float density = 1f;
            try { density = context.getResources().getDisplayMetrics().density; }
            catch (Throwable ignored) {}
            float pad = JawnThejawn.circlePadPx(density);
            float[] box = JawnThejawn.padBox(minX, minY, maxX, maxY, pad);
            int x = Math.max(0, Math.min(full.getWidth() - 1, Math.round(box[0])));
            int y = Math.max(0, Math.min(full.getHeight() - 1, Math.round(box[1])));
            int right = Math.max(x + 1, Math.min(full.getWidth(), Math.round(box[2])));
            int bottom = Math.max(y + 1, Math.min(full.getHeight(), Math.round(box[3])));
            int w = Math.max(1, right - x);
            int h = Math.max(1, bottom - y);
            float[] paddedTrail = JawnThejawn.padTrail(trailFlat, minX, minY,
                maxX, maxY, pad);
            Bitmap crop = Bitmap.createBitmap(full, x, y, w, h);
            full.recycle();
            if (paddedTrail != null && paddedTrail.length >= 6) {
                Bitmap mutable = crop.copy(Bitmap.Config.ARGB_8888, true);
                if (mutable != null && mutable != crop) { crop.recycle(); crop = mutable; }
                Canvas mc = new Canvas(crop);
                Path maskPath = new Path();
                maskPath.setFillType(Path.FillType.EVEN_ODD);
                maskPath.addRect(0, 0, crop.getWidth(), crop.getHeight(),
                    Path.Direction.CW);
                Path outline = new Path();
                for (int i = 0; i + 1 < paddedTrail.length; i += 2) {
                    float px = paddedTrail[i] - x;
                    float py = paddedTrail[i + 1] - y;
                    if (i == 0) { outline.moveTo(px, py); } else { outline.lineTo(px, py); }
                }
                outline.close();
                maskPath.addPath(outline);
                Paint black = new Paint();
                black.setColor(Color.BLACK);
                black.setStyle(Paint.Style.FILL);
                mc.drawPath(maskPath, black);
            }
            postLookBitmap(crop, shape);
        } catch (Throwable t) {
            try { full.recycle(); } catch (Throwable ignored) { }
            JawnLog.append("companion overlay: screen crop failed: " + t);
            postLookBitmap(null, shape);
        }
    }

    /** A completed circle: capture only (no model call), keep the image or
     *  accessibility text in memory, and open the bubble with action chips.
     *  Runs off the UI thread. */
    private static void circleLook(final float minX, final float minY,
                                   final float maxX, final float maxY,
                                   final List<float[]> trail,
                                   final String shape) {
        voiceNotice(T("Looking\u2026"));
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // Accessibility mode is preferred when it is enabled and
                    // can read text from the circled region; otherwise fall
                    // through to the existing WebView/screenshot path.
                    String region = JawnAccessibilityService.regionText(app,
                        minX, minY, maxX, maxY);
                    if (region != null && !region.isEmpty()) {
                        if (postLookText(app, region, shape)) { return; }
                    }
                    // Prefer the accessibility service's own screenshot: it
                    // needs no share-screen consent and works over any app.
                    // If the service is off or Android refuses, fall through.
                    float[] flat = new float[trail.size() * 2];
                    for (int i = 0; i < trail.size(); i++) {
                        flat[i * 2] = trail.get(i)[0];
                        flat[i * 2 + 1] = trail.get(i)[1];
                    }
                    Bitmap accessShot = JawnAccessibilityService
                        .takeAccessibilityScreenshot(app);
                    if (accessShot != null) {
                        lookAtScreenCrop(app, accessShot, minX, minY, maxX, maxY,
                            flat, shape);
                        return;
                    }
                    // The WebView snapshot is only honest while the manager
                    // page is actually on screen. Circled from another app
                    // (the overlay floats there too), page.draw() would
                    // crop our own hidden page, so fall back to a real
                    // MediaProjection capture of the foreground screen.
                    boolean pageOnScreen = managerPage != null && managerPage.isShown();
                    String image = pageOnScreen
                        ? circleSnapshotBase64(minX, minY, maxX, maxY, trail) : null;
                    if (image == null && !pageOnScreen) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                Object ctx = managerPage == null ? null : managerPage.getContext();
                                if (!(ctx instanceof android.app.Activity)) {
                                    showCapturedFailure(app, T("I could not look at that just now."));
                                    return;
                                }
                                JawnScreenCapture.capture((android.app.Activity) ctx,
                                    new JawnScreenCapture.Callback() {
                                        @Override public void onBitmap(Bitmap bmp) {
                                            if (bmp != null) {
                                                lookAtScreenCrop(app, bmp, minX, minY,
                                                    maxX, maxY, flat, shape);
                                            } else {
                                                showCapturedFailure(app,
                                                    T("I could not look at that just now."));
                                            }
                                        }
                                    });
                            }
                        });
                        return;
                    }
                    if (image != null) {
                        postLookImageBase64(app, image, shape);
                    }
                    else {
                        showCapturedFailure(app, T("I could not look at that just now."));
                    }
                } catch (Throwable ignored) { }
            }
        }, "jawn-circle-capture-look").start();
    }


    // ---- drag ----

    private static final class Drag implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private int downX;
        private int downY;
        private boolean dragging;
        private boolean longPressed;
        private final List<float[]> circlePoints = new ArrayList<>();
        private double circleSweep;
        private Double circleHeading;
        private boolean circleStarted;
        private boolean circleComplete;
        private int circleDir;
        private double circlePeak;
        private boolean circleCancelled;
        private String circleShape;
        /** One trail sample for the circled-area gesture (see circleLook). */
        private void circleTrack(float rawX, float rawY) {
            if (!circlePoints.isEmpty()) {
                float[] last = circlePoints.get(circlePoints.size() - 1);
                float dx = rawX - last[0], dy = rawY - last[1];
                if (Math.hypot(dx, dy) < dp(app, 4)) { return; }
                double heading = Math.atan2(dy, dx);
                if (circleHeading != null) {
                    double delta = heading - circleHeading;
                    while (delta > Math.PI) { delta -= 2 * Math.PI; }
                    while (delta < -Math.PI) { delta += 2 * Math.PI; }
                    circleSweep += Math.toDegrees(delta);
                }
                circleHeading = heading;
            }
            circlePoints.add(new float[]{rawX, rawY});
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (float[] pt : circlePoints) {
                minX = Math.min(minX, pt[0]); maxX = Math.max(maxX, pt[0]);
                minY = Math.min(minY, pt[1]); maxY = Math.max(maxY, pt[1]);
            }
            float span = Math.max(maxX - minX, maxY - minY);
            if (Math.abs(circleSweep) >= CIRCLE_START_DEG
                    && span >= dp(app, CIRCLE_MIN_SPAN_DP)) {
                circleStarted = true;
            }
            if (circleStarted) {
                if (circleDir == 0) {
                    circleDir = circleSweep >= 0 ? 1 : -1;
                }
                double signedSweep = circleSweep * circleDir;
                if (signedSweep > circlePeak) {
                    circlePeak = signedSweep;
                }
                if (circleComplete
                        && circlePeak - signedSweep >= CIRCLE_CANCEL_DEG) {
                    circleComplete = false;
                    circleCancelled = true;
                }
            }
            if (circleStarted && !circleCancelled
                    && maxX - minX >= dp(app, CIRCLE_MIN_SPAN_DP)
                    && maxY - minY >= dp(app, CIRCLE_MIN_SPAN_DP)) {
                double sweep = Math.abs(circleSweep);
                float[] first = circlePoints.get(0);
                boolean closed = sweep >= CIRCLE_CLOSE_DEG - 5
                    && Math.hypot(rawX - first[0], rawY - first[1])
                        <= Math.max(30f, Math.min(maxX - minX, maxY - minY) * 0.25f);
                if (sweep >= CIRCLE_COMPLETE_DEG || closed) {
                    circleComplete = true;
                    circleShape = circleClassify(circlePoints);
                }
            }
            if (circleStarted) {
                showCircleOverlay(circlePoints, circleComplete);
            }
        }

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
                    draggingNow = true;
                    if (moveAnimator != null) {
                        try { moveAnimator.cancel(); } catch (Throwable ignored) { }
                        moveAnimator = null;
                    }
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    downX = params.x;
                    downY = params.y;
                    dragging = false;
                    longPressed = false;
                    circlePoints.clear();
                    circleSweep = 0;
                    circleHeading = null;
                    circleStarted = false;
                    circleComplete = false;
                    circleDir = 0;
                    circlePeak = 0;
                    circleCancelled = false;
                    circleShape = null;
                    ui.removeCallbacks(longPress);
                    ui.postDelayed(longPress, 550);
                    return false;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && Math.hypot(dx, dy) < dp(app, 8)) { return false; }
                    ui.removeCallbacks(longPress);
                    dragging = true;
                    circleTrack(event.getRawX(), event.getRawY());
                    params.x = Math.round(downX + dx);
                    params.y = Math.round(downY + dy);
                    clamp(params, app);
                    update();
                    return true;
                case MotionEvent.ACTION_UP:
                    ui.removeCallbacks(longPress);
                    draggingNow = false;
                    if (longPressed) {
                        longPressed = false;
                        dragging = false;
                        return true;
                    }
                    if (circleComplete && dragging) {
                        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
                        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                        for (float[] pt : circlePoints) {
                            minX = Math.min(minX, pt[0]); maxX = Math.max(maxX, pt[0]);
                            minY = Math.min(minY, pt[1]); maxY = Math.max(maxY, pt[1]);
                        }
                        final float lx = minX, ly = minY, rx = maxX, ry = maxY;
                        final List<float[]> trail = new ArrayList<>(circlePoints);
                        final String shape = circleShape != null
                            ? circleShape : circleClassify(circlePoints);
                        showCircleOverlay(circlePoints, true);
                        /* Hold the green circle a beat so the completion
                           reads, then hide it and look. */
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                hideCircleOverlay();
                                circleLook(lx, ly, rx, ry, trail, shape);
                            }
                        }, 650);
                    }
                    else if (dragging) {
                        float flungPx = (float) Math.hypot(event.getRawX() - downRawX,
                            event.getRawY() - downRawY);
                        long flungMs = event.getEventTime() - event.getDownTime();
                        if (JawnCompanionBubble.isFling(flungPx, flungMs, dp(app, 80))) {
                            /* A throw is a gesture, not a drop: put him back where
                               it began and toggle the native Guide panel. */
                            params.x = Math.round(downX);
                            params.y = Math.round(downY);
                            if (app != null) { clamp(params, app); }
                            update();
                            hideBubble();
                            togglePanel();
                        }
                        else {
                            remember(app, params, System.currentTimeMillis() + MANUAL_HOLD_MS);
                        }
                    }
                    else if (event.getEventTime() - event.getDownTime() < 240) {
                        tapFace();
                    }
                    if (circleStarted && !circleComplete) { hideCircleOverlay(); }
                    dragging = false;
                    return false;
                case MotionEvent.ACTION_CANCEL:
                    if (circleStarted) { hideCircleOverlay(); }
                    draggingNow = false;
                    ui.removeCallbacks(longPress);
                    longPressed = false;
                    if (dragging) {
                        remember(app, params, System.currentTimeMillis() + MANUAL_HOLD_MS);
                    }
                    dragging = false;
                    return false;
                default:
                    return false;
            }
        }
    }


    // ---- the speech bubble -------------------------------------------------

    private static GradientDrawable roundedBackground(int color, float radiusDp,
            int strokeColor, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(app, radiusDp));
        if (strokeDp > 0f) {
            d.setStroke(Math.max(1, dp(app, strokeDp)), strokeColor);
        }
        return d;
    }

    private static TextView bubbleIcon(String label, String description) {
        TextView button = new TextView(app);
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(COL_INK);
        button.setGravity(Gravity.CENTER);
        button.setPadding(0, 0, 0, 0);
        button.setBackground(roundedBackground(COL_PANEL_2, 7f, COL_LINE, 1f));
        button.setClickable(true);
        button.setFocusable(true);
        button.setContentDescription(description);
        return button;
    }

    private static TextView bubbleAction(String label) {
        TextView button = new TextView(app);
        button.setText(label);
        button.setTextSize(12);
        button.setTextColor(COL_INK);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(app, 8), dp(app, 3), dp(app, 8), dp(app, 3));
        button.setBackground(roundedBackground(COL_PANEL_2, 999f, COL_LINE, 1f));
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    private static TextView bubbleLine(int background) {
        TextView line = new TextView(app);
        line.setTextColor(COL_INK);
        line.setTextSize(13);
        line.setLineSpacing(dp(app, 2), 1f);
        line.setPadding(dp(app, 8), dp(app, 4), dp(app, 8), dp(app, 4));
        line.setBackground(roundedBackground(background, 9f, COL_LINE, 1f));
        line.setVisibility(View.GONE);
        return line;
    }

    private static TextView addBubbleChip(LinearLayout row, String label,
            View.OnClickListener click) {
        if (row == null) { return null; }
        TextView chip = bubbleAction(label);
        chip.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        if (row.getChildCount() > 0) { lp.leftMargin = dp(app, 4); }
        row.addView(chip, lp);
        return chip;
    }


    // ---- circle capture actions, context-aware tap, shared thread ---------

    private static void showCaptureResult(String text) {
        if (bubble == null || !bubbleCaptureActive) { return; }
        bubbleTextValue = text == null ? "" : text;
        paintBubble();
    }

    private static void runCaptureAction(final String op) {
        if (!bubbleCaptureActive) { return; }
        final Context context = app;
        if (op == null) { return; }
        if ("copy".equals(op)) { copyCapture(); return; }
        if ("screenshot".equals(op)) { openShotChooser(); return; }
        if (!"detect".equals(op) && !"read".equals(op) && !"translate".equals(op)) { return; }
        final String text = bubbleCaptureText == null ? "" : bubbleCaptureText;
        final String image = bubbleCaptureImage == null ? "" : bubbleCaptureImage;
        final String shape = bubbleCaptureShape == null ? "" : bubbleCaptureShape;
        if (context == null) { return; }
        if (text.trim().isEmpty() && image.trim().isEmpty()) {
            showCaptureResult(T("Nothing to look at."));
            return;
        }
        showCaptureResult(T("Working\u2026"));
        new Thread(() -> {
            String body = JawnThejawn.lookBody(op, text, image, shape, null);
            String raw = managerRequest(context, "/manager/sound/wake/look", body, 120000);
            JSONObject json = parseJsonObject(raw);
            boolean ok = okJson(json);
            String out = "";
            boolean speak = false;
            if (!ok) {
                String err = json == null ? "" : json.optString("error", "");
                out = err.isEmpty()
                    ? ("translate".equals(op) ? T("I could not translate that.")
                        : T("I could not look at that just now."))
                    : err;
            }
            else if ("translate".equals(op)) {
                out = json.optString("translation", json.optString("text", ""));
                if (out.isEmpty()) { out = T("Nothing came back."); }
            }
            else if ("read".equals(op)) {
                out = json.optString("text", "");
                if (out.isEmpty()) { out = T("Nothing came back."); }
                Object sp = json.opt("speak");
                speak = (sp instanceof Boolean) ? (Boolean) sp : json.optInt("speak", 0) == 1;
            }
            else {
                out = json.optString("text", "");
                if (out.isEmpty()) { out = T("Nothing came back."); }
            }
            final String reply = out;
            final boolean shouldSpeak = speak;
            ui.post(() -> {
                if (bubble == null || !bubbleCaptureActive) { return; }
                showCaptureResult(reply);
                if ("read".equals(op) && shouldSpeak) { speakAnswer(context, reply); }
            });
        }, "jawn-thejawn-capture-act").start();
    }

    private static void copyCapture() {
        final Context context = app;
        if (context == null) { return; }
        String text = bubbleCaptureText == null ? "" : bubbleCaptureText;
        String image = bubbleCaptureImage == null ? "" : bubbleCaptureImage;
        try {
            ClipboardManager clipboard = (ClipboardManager) context
                .getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                showCaptureResult(T("I could not copy that."));
                return;
            }
            if (!text.trim().isEmpty()) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Jawn", text));
                showCaptureResult(T("Copied."));
                return;
            }
            if (image.trim().isEmpty()) {
                showCaptureResult(T("Nothing to look at."));
                return;
            }
            byte[] bytes = Base64.decode(JawnThejawn.stripDataUri(image), Base64.DEFAULT);
            File dir = new File(context.getCacheDir(), "captures");
            if (!dir.exists() && !dir.mkdirs()) {
                showCaptureResult(T("I could not copy that."));
                return;
            }
            File file = new File(dir, "jawn-capture-" + System.currentTimeMillis() + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }
            Uri uri = FileProvider.getUriForFile(context,
                context.getPackageName() + ".jawnupdates", file);
            try {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("image/png");
                List<ResolveInfo> targets = context.getPackageManager()
                    .queryIntentActivities(send, 0);
                if (targets != null) {
                    for (ResolveInfo info : targets) {
                        if (info == null || info.activityInfo == null) { continue; }
                        try {
                            context.grantUriPermission(info.activityInfo.packageName, uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
            ClipData clip = ClipData.newUri(context.getContentResolver(), "Jawn capture", uri);
            clipboard.setPrimaryClip(clip);
            showCaptureResult(T("Copied."));
        } catch (Throwable t) {
            JawnLog.append("companion bubble: copy failed: " + t);
            showCaptureResult(T("I could not copy that."));
        }
    }

    private static void openShotChooser() {
        if (!bubbleCaptureActive || bubble == null) { return; }
        if (bubbleCaptureImage == null || bubbleCaptureImage.trim().isEmpty()) {
            showCaptureResult(T("No picture to save."));
            return;
        }
        if (bubbleShotPanel == null) { return; }
        bubbleShotSelectedApp = "";
        bubbleShotSettingText = true;
        if (bubbleShotApp != null) { bubbleShotApp.setText(""); }
        bubbleShotSettingText = false;
        if (bubbleShotSuggestions != null) { bubbleShotSuggestions.removeAllViews(); }
        bubbleShotPanel.setVisibility(View.VISIBLE);
        scheduleShotSuggestions();
        paintBubble();
    }

    private static void hideShotChooser() {
        bubbleShotSelectedApp = "";
        bubbleShotGeneration++;
        if (bubbleShotDebounce != null) {
            ui.removeCallbacks(bubbleShotDebounce);
            bubbleShotDebounce = null;
        }
        if (bubbleShotPanel != null) { bubbleShotPanel.setVisibility(View.GONE); }
        if (bubbleShotSuggestions != null) { bubbleShotSuggestions.removeAllViews(); }
        if (bubbleShotApp != null) {
            bubbleShotSettingText = true;
            bubbleShotApp.setText("");
            bubbleShotSettingText = false;
        }
        paintBubble();
    }

    private static void scheduleShotSuggestions() {
        if (bubbleShotDebounce != null) { ui.removeCallbacks(bubbleShotDebounce); }
        final String q = bubbleShotApp == null ? ""
            : bubbleShotApp.getText().toString().trim();
        final int generation = ++bubbleShotGeneration;
        if (app == null) { return; }
        bubbleShotDebounce = () -> {
            bubbleShotDebounce = null;
            fetchShotSuggestions(q, generation);
        };
        ui.postDelayed(bubbleShotDebounce, 220L);
    }

    private static void fetchShotSuggestions(final String q, final int generation) {
        final Context context = app;
        if (context == null) { return; }
        new Thread(() -> {
            String raw = managerGet(context, JawnThejawn.suggestPath(q, 6));
            JSONObject json = parseJsonObject(raw);
            JSONArray apps = json == null ? null : json.optJSONArray("apps");
            final List<String[]> items = new ArrayList<>();
            if (apps != null) {
                for (int i = 0; i < apps.length(); i++) {
                    JSONObject row = apps.optJSONObject(i);
                    if (row == null) { continue; }
                    String appKey = row.optString("app", "").trim();
                    String title = row.optString("title", appKey).trim();
                    if (appKey.isEmpty()) { continue; }
                    items.add(new String[]{appKey, title.isEmpty() ? appKey : title});
                }
            }
            ui.post(() -> applyShotSuggestions(items, generation));
        }, "jawn-thejawn-suggest").start();
    }

    private static void applyShotSuggestions(final List<String[]> items,
                                             final int generation) {
        if (generation != bubbleShotGeneration || bubble == null
                || !bubbleCaptureActive || bubbleShotSuggestions == null) { return; }
        bubbleShotSuggestions.removeAllViews();
        if (items == null || items.isEmpty()) { return; }
        int count = Math.min(6, items.size());
        for (int i = 0; i < count; i++) {
            final String appKey = items.get(i)[0];
            final String title = items.get(i)[1];
            TextView row = new TextView(app);
            row.setText(title);
            row.setTextColor(COL_INK);
            row.setTextSize(12);
            row.setPadding(dp(app, 8), dp(app, 4), dp(app, 8), dp(app, 4));
            row.setBackground(roundedBackground(COL_PANEL_2, 6f, COL_LINE, 1f));
            row.setClickable(true);
            row.setFocusable(true);
            row.setContentDescription(title);
            row.setOnClickListener(v -> {
                bubbleShotSelectedApp = appKey;
                bubbleShotSettingText = true;
                if (bubbleShotApp != null) { bubbleShotApp.setText(title); }
                bubbleShotSettingText = false;
                if (bubbleShotSuggestions != null) {
                    bubbleShotSuggestions.removeAllViews();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) { lp.topMargin = dp(app, 3); }
            bubbleShotSuggestions.addView(row, lp);
        }
    }

    private static void saveCaptureScreenshot() {
        if (bubble == null || !bubbleCaptureActive) { return; }
        final Context context = app;
        if (context == null) { return; }
        final String image = bubbleCaptureImage == null ? "" : bubbleCaptureImage;
        if (image.trim().isEmpty()) {
            showCaptureResult(T("No picture to save."));
            return;
        }
        String target = bubbleShotSelectedApp == null ? "" : bubbleShotSelectedApp.trim();
        if (target.isEmpty() && bubbleShotApp != null) {
            target = bubbleShotApp.getText().toString().trim();
        }
        final String appParam = target;
        final String shape = bubbleCaptureShape == null ? "" : bubbleCaptureShape;
        showCaptureResult(T("Saving\u2026"));
        new Thread(() -> {
            String body = JawnThejawn.captureSaveBody(image, appParam, shape);
            String raw = managerPost(context, "/manager/thejawn/capture/save", body);
            JSONObject json = parseJsonObject(raw);
            boolean ok = okJson(json);
            String appName = json == null ? "" : json.optString("app_name",
                json.optString("app", ""));
            boolean unclaimed = json != null && (json.optInt("unclaimed", 0) == 1
                || json.optBoolean("unclaimed", false));
            String error = json == null ? "" : json.optString("error", "");
            final String message = JawnThejawn.savedConfirmation(ok, appName,
                unclaimed, error);
            ui.post(() -> {
                if (bubble == null || !bubbleCaptureActive) { return; }
                if (ok) { hideShotChooser(); }
                showCaptureResult(message);
            });
        }, "jawn-thejawn-capture-save").start();
    }

    private static void clearBubbleContext() {
        bubbleContextGeneration++;
        bubbleContextActive = false;
        bubbleContextActions = null;
        bubbleContextPackage = "";
        bubbleContextApp = "";
        bubbleContextTitle = "";
        bubbleContextText = "";
        bubbleContextSelection = "";
        if (bubbleContextRow != null) { bubbleContextRow.setVisibility(View.GONE); }
        if (bubbleContextLabel != null) { bubbleContextLabel.setText(""); }
        if (bubbleContextResult != null) {
            bubbleContextResult.setText("");
            bubbleContextResult.setVisibility(View.GONE);
        }
        if (bubbleContextChips != null) { bubbleContextChips.removeAllViews(); }
        clearBubbleSuggestions();
    }

    private static void loadBubbleContext() {
        final Context context = app;
        if (context == null) { return; }
        final int generation = ++bubbleContextGeneration;
        new Thread(() -> {
            String pkg = "";
            String label = "";
            String title = "";
            String text = "";
            String selection = "";
            try {
                JSONObject ctx = JawnAccessibilityService.context(context, null);
                if (ctx != null) {
                    pkg = ctx.optString("package", "");
                    label = ctx.optString("label", "");
                    title = ctx.optString("window_title", "");
                    text = ctx.optString("text", "");
                    selection = ctx.optString("selection", "");
                }
            } catch (Throwable ignored) { }
            if (label.trim().isEmpty() && !pkg.trim().isEmpty()) {
                try {
                    PackageManager pm = context.getPackageManager();
                    CharSequence cs = pm.getApplicationLabel(
                        pm.getApplicationInfo(pkg, 0));
                    if (cs != null) { label = cs.toString(); }
                } catch (Throwable ignored) { }
            }
            final String appKey = JawnThejawn.appKey(label);
            text = JawnThejawn.truncate(text, 6000);
            selection = JawnThejawn.truncate(selection, 4000);
            String url = JawnThejawn.firstUrl(title, text);
            String contextJson = "";
            try {
                JSONObject payload = new JSONObject();
                payload.put("package", pkg);
                payload.put("label", label);
                payload.put("app", appKey);
                payload.put("title", title);
                payload.put("url", url);
                payload.put("text", text);
                payload.put("selection", selection);
                contextJson = payload.toString();
            } catch (Throwable ignored) { }
            final String fpkg = pkg;
            final String flabel = label;
            final String ftitle = title;
            final String furl = url;
            final String ftext = text;
            final String fselection = selection;
            String body = JawnThejawn.contextBody(contextJson, appKey, flabel, fpkg,
                ftitle, furl, fselection, ftext, "");
            String raw = managerPost(context, "/manager/thejawn/context", body);
            ui.post(() -> {
                if (generation != bubbleContextGeneration || bubble == null
                        || bubbleCaptureActive || bubbleUnsolicited) { return; }
                bubbleContextPackage = fpkg;
                bubbleContextApp = appKey;
                bubbleContextTitle = ftitle;
                bubbleContextText = ftext;
                bubbleContextSelection = fselection;
                applyBubbleContext(raw, generation);
            });
        }, "jawn-thejawn-context").start();
    }

    private static void applyBubbleContext(String raw, int generation) {
        if (generation != bubbleContextGeneration || bubble == null
                || bubbleCaptureActive || bubbleUnsolicited) { return; }
        JSONObject json = parseJsonObject(raw);
        if (json == null || !okJson(json)) {
            clearBubbleContext();
            paintBubble();
            return;
        }
        String label = json.optString("label", "");
        String detail = json.optString("detail", "");
        if (!label.trim().isEmpty()) { label = T(label.trim()); }
        if (!detail.trim().isEmpty()) { detail = T(detail.trim()); }
        JSONArray actions = json.optJSONArray("actions");
        String pkg = json.optString("package", bubbleContextPackage);
        String appKey = json.optString("app", bubbleContextApp);
        if (pkg != null && !pkg.isEmpty()) { bubbleContextPackage = pkg; }
        if (appKey != null && !appKey.isEmpty()) { bubbleContextApp = appKey; }
        bubbleContextActions = actions;
        String display = label;
        if (!detail.isEmpty()) {
            display = display.isEmpty() ? detail : display + " \u00b7 " + detail;
        }
        bubbleContextActive = !(display.isEmpty()
            && (actions == null || actions.length() == 0));
        if (bubbleContextLabel != null) {
            bubbleContextLabel.setText(display);
            bubbleContextLabel.setVisibility(display.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (bubbleContextChips != null) {
            bubbleContextChips.removeAllViews();
            if (actions != null) {
                int count = Math.min(4, actions.length());
                for (int i = 0; i < count; i++) {
                    JSONObject act = actions.optJSONObject(i);
                    if (act == null) { continue; }
                    String alabel = act.optString("label",
                        act.optString("id", act.optString("op", "")));
                    if (alabel.trim().isEmpty()) { continue; }
                    addBubbleChip(bubbleContextChips, T(alabel.trim()),
                        v -> runContextAction(act));
                }
            }
        }
        if (bubbleContextResult != null) {
            bubbleContextResult.setText("");
            bubbleContextResult.setVisibility(View.GONE);
        }
        clearBubbleSuggestions();
        paintBubble();
    }

    private static void showContextResult(String text) {
        if (bubble == null) { return; }
        if (bubbleContextResult != null) {
            bubbleContextResult.setText(text == null ? "" : text);
            bubbleContextResult.setVisibility(
                text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        }
        paintBubble();
    }

    /** The suggestions list a reconcile reply carries: either a bare array or
     *  the {"suggestions": [...]} payload the suggestion action returns. */
    private static JSONArray extractBubbleSuggestions(JSONObject json) {
        if (json == null) { return null; }
        JSONArray direct = json.optJSONArray("suggestions");
        if (direct != null) { return direct; }
        JSONObject wrapped = json.optJSONObject("suggestions");
        return wrapped == null ? null : wrapped.optJSONArray("suggestions");
    }

    private static void clearBubbleSuggestions() {
        if (bubbleSuggestionsBox != null) {
            bubbleSuggestionsBox.removeAllViews();
            bubbleSuggestionsBox.setVisibility(View.GONE);
        }
    }

    /** Show the reconcile findings inside the speech bubble, each with its
     *  Record / Dismiss actions, so a transaction can be added without leaving
     *  the bubble. */
    private static void applyBubbleSuggestions(JSONArray rows) {
        if (bubbleSuggestionsBox == null) { return; }
        bubbleSuggestionsBox.removeAllViews();
        if (rows == null || rows.length() == 0) {
            bubbleSuggestionsBox.setVisibility(View.GONE);
            if (bubble != null) {
                bubble.post(() -> { if (bubble != null) { placeBubble(); } });
            }
            return;
        }
        TextView head = new TextView(app);
        head.setText(T("Suggested actions"));
        head.setTextColor(COL_MUTED);
        head.setTextSize(11.5f);
        head.setPadding(dp(app, 2), dp(app, 3), dp(app, 2), dp(app, 2));
        bubbleSuggestionsBox.addView(head, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        int count = Math.min(rows.length(), 80);
        for (int i = 0; i < count; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) { continue; }
            String title = row.optString("title", "");
            String detail = row.optString("detail", "");
            String id = row.optString("id", "");
            LinearLayout card = new LinearLayout(app);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(roundedBackground(COL_PANEL_2, 9f, COL_LINE, 1f));
            card.setPadding(dp(app, 8), dp(app, 6), dp(app, 8), dp(app, 6));
            if (!title.isEmpty()) {
                TextView tv = new TextView(app);
                tv.setText(T(title));
                tv.setTextColor(COL_INK);
                tv.setTextSize(12.5f);
                tv.setLineSpacing(dp(app, 1), 1f);
                card.addView(tv, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            if (!detail.isEmpty()) {
                TextView tv = new TextView(app);
                tv.setText(T(detail));
                tv.setTextColor(COL_MUTED);
                tv.setTextSize(12f);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
                dlp.topMargin = dp(app, 2);
                card.addView(tv, dlp);
            }
            JSONArray actions = row.optJSONArray("actions");
            if (actions != null && actions.length() > 0 && !id.isEmpty()) {
                LinearLayout chips = new LinearLayout(app);
                chips.setOrientation(LinearLayout.HORIZONTAL);
                chips.setGravity(Gravity.CENTER_VERTICAL);
                int maxActions = Math.min(4, actions.length());
                for (int j = 0; j < maxActions; j++) {
                    JSONObject act = actions.optJSONObject(j);
                    if (act == null) { continue; }
                    String aop = act.optString("id", "");
                    String alabel = act.optString("label", aop);
                    if (aop.isEmpty() || alabel.isEmpty()) { continue; }
                    final String fid = id;
                    final String fop = aop;
                    addBubbleChip(chips, T(alabel), v -> runBubbleSuggestionAction(fid, fop));
                }
                if (chips.getChildCount() > 0) {
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                    clp.topMargin = dp(app, 4);
                    card.addView(chips, clp);
                }
            }
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(app, 5);
            bubbleSuggestionsBox.addView(card, cardLp);
        }
        bubbleSuggestionsBox.setVisibility(View.VISIBLE);
        if (bubble != null) {
            bubble.post(() -> { if (bubble != null) { placeBubble(); } });
        }
    }

    private static void runBubbleSuggestionAction(final String id, final String op) {
        final Context context = app;
        if (context == null || id == null || id.isEmpty() || op == null || op.isEmpty()) { return; }
        showContextResult(T("Working\u2026"));
        new Thread(() -> {
            String body = "id=" + JawnThejawn.urlEncode(id)
                + "&op=" + JawnThejawn.urlEncode(op);
            String raw = managerPost(context, "/manager/accessibility/suggestions/act", body);
            JSONObject json = parseJsonObject(raw);
            boolean ok = json != null && okJson(json);
            JSONArray rows = ok ? extractBubbleSuggestions(json) : null;
            String reply = "";
            if (!ok) {
                String err = json == null ? "" : json.optString("error", "");
                reply = err.isEmpty() ? T("That action could not be completed.") : err;
            }
            else if ("record".equals(op)) {
                reply = T("Recorded.");
            }
            final String freply = reply;
            final boolean fok = ok;
            final JSONArray frows = rows;
            ui.post(() -> {
                if (bubble == null || bubbleSuggestionsBox == null) { return; }
                if (!fok) {
                    showContextResult(freply);
                    return;
                }
                showContextResult(freply);
                if (frows != null) { applyBubbleSuggestions(frows); }
                paintBubble();
            });
        }, "jawn-thejawn-suggestion-act").start();
    }

    private static void runContextAction(final JSONObject action) {
        if (action == null) { return; }
        String op = action.optString("op", action.optString("id", ""));
        if ("web_measure".equals(op)) { handleWebMeasure(action); return; }
        if ("web_save".equals(op)) {
            String text = action.optString("text", "");
            if (text.trim().isEmpty()) { text = bubbleContextSelection; }
            handleWebSave(text);
            return;
        }
        if (!"reconcile".equals(op) && !"save_transcript".equals(op)
                && !"save_selection".equals(op) && !"translate_selection".equals(op)
                && !"read_selection".equals(op)) {
            showContextResult(T("I do not know how to do that."));
            return;
        }
        String text = action.optString("text", "");
        if (text.isEmpty()) { text = bubbleContextSelection; }
        if (text.isEmpty()) { text = bubbleContextText; }
        String pkg = action.optString("package", bubbleContextPackage);
        String appKey = action.optString("app", bubbleContextApp);
        String to = action.optString("to", "");
        String account = action.optString("account", "");
        runContextAct(op, pkg, appKey, text, to, account);
    }

    private static void runContextAct(final String op, final String pkg,
            final String appKey, final String text, final String to,
            final String account) {
        final Context context = app;
        if (context == null) { return; }
        showContextResult(T("Working\u2026"));
        clearBubbleSuggestions();
        new Thread(() -> {
            StringBuilder body = new StringBuilder();
            body.append("op=").append(JawnThejawn.urlEncode(op));
            if (pkg != null && !pkg.isEmpty()) {
                body.append("&package=").append(JawnThejawn.urlEncode(pkg));
            }
            if (appKey != null && !appKey.isEmpty()) {
                body.append("&app=").append(JawnThejawn.urlEncode(appKey));
            }
            if (text != null && !text.isEmpty()) {
                body.append("&text=").append(JawnThejawn.urlEncode(text));
            }
            if (to != null && !to.isEmpty()) {
                body.append("&to=").append(JawnThejawn.urlEncode(to));
            }
            if (account != null && !account.isEmpty()) {
                body.append("&account=").append(JawnThejawn.urlEncode(account));
            }
            String raw = managerPost(context, "/manager/thejawn/context/act", body.toString());
            JSONObject json = parseJsonObject(raw);
            String reply = contextActionText(json, op, text);
            boolean speak = json != null && (json.optBoolean("speak", false)
                || json.optInt("speak", 0) == 1);
            final boolean reconcileOp = "reconcile".equals(op);
            final JSONArray suggestionRows = reconcileOp ? extractBubbleSuggestions(json) : null;
            ui.post(() -> {
                if (bubble == null || !bubbleContextActive || bubbleCaptureActive
                        || bubbleUnsolicited) { return; }
                showContextResult(reply);
                if (reconcileOp) { applyBubbleSuggestions(suggestionRows); }
                else { clearBubbleSuggestions(); }
                if ("read_selection".equals(op) && speak) {
                    speakAnswer(context, reply);
                }
            });
        }, "jawn-thejawn-context-act").start();
    }

    private static String contextActionText(JSONObject json, String op, String fallbackText) {
        if (json == null) { return T("That action could not be completed."); }
        if (!okJson(json)) {
            String err = json.optString("error", "");
            return err.isEmpty() ? T("That action could not be completed.") : err;
        }
        String text = json.optString("text", "");
        if ("translate_selection".equals(op)) {
            String tr = json.optString("translation", "");
            if (!tr.isEmpty()) { return tr; }
            return text.isEmpty() ? T("Translated.") : text;
        }
        if ("read_selection".equals(op)) {
            if (!text.isEmpty()) { return text; }
            String sel = json.optString("selection", "");
            return sel.isEmpty() ? fallbackText : sel;
        }
        if (!text.isEmpty()) { return text; }
        if ("reconcile".equals(op)) { return T("Checked."); }
        return T("Saved.");
    }

    private static void handleWebMeasure(JSONObject action) {
        final Context context = app;
        if (context == null) { return; }
        String url = action == null ? "" : action.optString("url", "");
        String appKey = action == null ? "" : action.optString("app", "");
        String title = action == null ? "" : action.optString("title", "");
        pendingWebMeasureUrl = url == null ? "" : url.trim();
        pendingWebMeasureApp = appKey == null ? "" : appKey.trim();
        pendingWebMeasureTitle = title == null ? "" : title.trim();
        WebView page = managerPage;
        boolean onScreen = false;
        try {
            onScreen = page != null && page.isAttachedToWindow() && page.isShown()
                && page.hasWindowFocus();
        } catch (Throwable ignored) { onScreen = false; }
        if (onScreen) {
            pendingWebMeasure = true;
            int token = ++webMeasureToken;
            runWebMeasureJs(page, 0, token);
            return;
        }
        /* The picker lives in the manager WebView's page. If it is not the
           window in front, bring it forward first; onResume/onPageFinished
           then call webMeasureIfPending(), which runs the page's own opener. */
        pendingWebMeasure = true;
        int token = ++webMeasureToken;
        showContextResult(pendingWebMeasureUrl.isEmpty()
            ? T("Opening the website\u2026") : T("Opening the website\u2026"));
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
            pendingWebMeasure = false;
            showContextResult(T("Open a website in Web to use its data as a measure."));
            return;
        }
        if (page != null) {
            page.postDelayed(() -> runWebMeasureJs(page, 0, token), 600);
        }
    }

    /** The manager WebView is in front (or just loaded): run a web-measure
     *  request that was waiting for it. Safe to call on every resume and load. */
    public static void webMeasureIfPending(WebView page) {
        if (!pendingWebMeasure || page == null) { return; }
        int token = ++webMeasureToken;
        runWebMeasureJs(page, 0, token);
    }

    private static void runWebMeasureJs(final WebView page, final int attempt,
            final int token) {
        if (!pendingWebMeasure || page == null || token != webMeasureToken) { return; }
        String site = "{}";
        try {
            JSONObject opts = new JSONObject();
            if (pendingWebMeasureUrl != null && !pendingWebMeasureUrl.isEmpty()) {
                opts.put("url", pendingWebMeasureUrl);
            }
            if (pendingWebMeasureApp != null && !pendingWebMeasureApp.isEmpty()) {
                opts.put("app", pendingWebMeasureApp);
            }
            if (pendingWebMeasureTitle != null && !pendingWebMeasureTitle.isEmpty()) {
                opts.put("title", pendingWebMeasureTitle);
            }
            site = opts.toString();
        } catch (Throwable ignored) { }
        String js = "(function(){try{"
            + "return (typeof window.jawnosWebMeasureOpen==='function')"
            + "?window.jawnosWebMeasureOpen(" + site + "):'missing';"
            + "}catch(e){return 'error';}})()";
        try {
            page.evaluateJavascript(js, value -> {
                if (!pendingWebMeasure || token != webMeasureToken) { return; }
                String status = JawnThejawn.webMeasureStatus(value);
                if ("opening".equals(status) && attempt < 20) {
                    page.postDelayed(
                        () -> runWebMeasureJs(page, attempt + 1, token), 700);
                    return;
                }
                if (("missing".equals(status) || "empty".equals(status))
                        && attempt < 8) {
                    page.postDelayed(
                        () -> runWebMeasureJs(page, attempt + 1, token), 600);
                    return;
                }
                pendingWebMeasure = false;
                final String message = JawnThejawn.webMeasureOpened(status)
                    ? T("Choose the value to measure on the page.")
                    : ("opening".equals(status)
                        ? T("Opening the website\u2026")
                        : T("Open a website in Web to use its data as a measure."));
                ui.post(() -> {
                    if (bubble != null && bubbleContextActive && !bubbleCaptureActive
                            && !bubbleUnsolicited) {
                        showContextResult(message);
                    }
                    else if (app != null) {
                        try {
                            android.widget.Toast.makeText(app, message,
                                android.widget.Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) { }
                    }
                });
            });
        } catch (Throwable t) {
            if (attempt < 2) {
                page.postDelayed(() -> runWebMeasureJs(page, attempt + 1, token), 600);
            }
            else {
                pendingWebMeasure = false;
                ui.post(() -> showContextResult(
                    T("Open a website in Web to use its data as a measure.")));
            }
        }
    }

    private static void handleWebSave(String text) {
        final Context context = app;
        if (context == null) { return; }
        final String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            showContextResult(T("Select the text you want to save first."));
            return;
        }
        showContextResult(T("Saving\u2026"));
        new Thread(() -> {
            String body = "text=" + JawnThejawn.urlEncode(trimmed)
                + "&category=&timestamp=" + System.currentTimeMillis();
            String raw = managerPost(context, "/manager/note_save", body);
            JSONObject json = parseJsonObject(raw);
            String error = json == null ? "" : json.optString("error", "");
            boolean ok = json != null && json.optInt("ok", 1) != 0 && error.isEmpty();
            final String message = !ok
                ? (error.isEmpty() ? T("I could not save that.") : error)
                : T("Saved to Notes.");
            ui.post(() -> {
                if (bubble == null || !bubbleContextActive || bubbleCaptureActive
                        || bubbleUnsolicited) { return; }
                showContextResult(message);
            });
        }, "jawn-thejawn-web-save").start();
    }

    private static boolean samePair(String[] a, String[] b) {
        if (a == null || b == null || a.length < 2 || b.length < 2) { return false; }
        return String.valueOf(a[0]).trim().equals(String.valueOf(b[0]).trim())
            && String.valueOf(a[1]).trim().equals(String.valueOf(b[1]).trim());
    }

    private static List<String[]> localBubblePairs() {
        List<String[]> pairs = new ArrayList<>();
        if (!bubbleYouPrevValue.trim().isEmpty()
                && !bubbleReplyPrevValue.trim().isEmpty()
                && !bubbleReplyPrevValue.startsWith("Thinking")) {
            pairs.add(new String[]{bubbleYouPrevValue.trim(), bubbleReplyPrevValue.trim()});
        }
        if (!bubbleYouValue.trim().isEmpty()
                && !bubbleReplyValue.trim().isEmpty()
                && !bubbleReplyValue.startsWith("Thinking")) {
            pairs.add(new String[]{bubbleYouValue.trim(), bubbleReplyValue.trim()});
        }
        return pairs;
    }

    /** The character the page reports on the glass, or "" when unknown. */
    private static String companionCharacter() {
        String json = lastLayout;
        if (json == null || json.isEmpty()) { return ""; }
        try {
            String character = new JSONObject(json).optString("character", "").trim();
            if (!character.isEmpty() && !"shuffle".equalsIgnoreCase(character)) {
                return character;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static void loadBubbleThread() {
        final Context context = app;
        if (context == null || bubbleCaptureActive) { return; }
        final String character = companionCharacter();
        final int generation = ++bubbleThreadGeneration;
        new Thread(() -> {
            String raw = managerRequest(context, JawnThejawn.threadPath(6, character), null, 8000);
            JSONObject json = parseJsonObject(raw);
            if (json == null || !okJson(json)) { return; }
            JSONArray turns = json.optJSONArray("turns");
            if (turns == null || turns.length() == 0) { return; }
            final List<String[]> remote = new ArrayList<>();
            String pendingUser = null;
            for (int i = 0; i < turns.length(); i++) {
                JSONObject turn = turns.optJSONObject(i);
                if (turn == null) { continue; }
                String role = turn.optString("role", "");
                String content = turn.optString("content", "").trim();
                if (content.isEmpty()) { continue; }
                if ("user".equals(role)) {
                    pendingUser = content;
                }
                else if ("assistant".equals(role)) {
                    if (content.startsWith("{") || content.startsWith("[")) { continue; }
                    if (pendingUser != null) {
                        remote.add(new String[]{pendingUser, content});
                        pendingUser = null;
                    }
                }
            }
            if (remote.size() > 2) {
                remote.subList(0, remote.size() - 2).clear();
            }
            final List<String[]> remoteFinal = remote;
            ui.post(() -> applyBubbleThreadPairs(remoteFinal, generation));
        }, "jawn-thejawn-thread").start();
    }

    private static void applyBubbleThreadPairs(List<String[]> remote, int generation) {
        if (generation != bubbleThreadGeneration || bubble == null
                || bubbleCaptureActive || bubbleUnsolicited || bubbleBusy) { return; }
        if (remote == null || remote.isEmpty()) { return; }
        List<String[]> local = localBubblePairs();
        List<String[]> chosen = remote;
        if (!local.isEmpty()) {
            String[] localLast = local.get(local.size() - 1);
            String[] remoteLast = remote.get(remote.size() - 1);
            boolean sameLast = samePair(localLast, remoteLast);
            boolean remoteHasLocal = false;
            for (String[] pair : remote) {
                if (samePair(pair, localLast)) { remoteHasLocal = true; break; }
            }
            boolean localHasRemote = false;
            for (String[] pair : local) {
                if (samePair(pair, remoteLast)) { localHasRemote = true; break; }
            }
            if (sameLast) {
                chosen = remote.size() > local.size() ? remote : local;
            }
            else if (remoteHasLocal) {
                chosen = remote;
            }
            else if (localHasRemote) {
                chosen = local;
            }
            else {
                chosen = remote;
            }
        }
        if (chosen == null || chosen.isEmpty()) { return; }
        String[] last = chosen.get(chosen.size() - 1);
        if (chosen.size() >= 2) {
            String[] prev = chosen.get(chosen.size() - 2);
            bubbleYouPrevValue = prev[0];
            bubbleReplyPrevValue = prev[1];
        }
        else if (!samePair(last, new String[]{bubbleYouValue, bubbleReplyValue})) {
            bubbleYouPrevValue = "";
            bubbleReplyPrevValue = "";
        }
        bubbleYouValue = last[0];
        bubbleReplyValue = last[1];
        bubbleChatOpen = true;
        if (bubbleExchangeAt == 0L) { bubbleExchangeAt = System.currentTimeMillis(); }
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        paintBubble();
    }

    /** The server owns the canned openers (`Voice.pm`
     *  voice_companion_greetings); the last overlay reading is cached here so
     *  opening the bubble still shows a line at once, with no fetch on the
     *  tap. The house's single opener is the pre-fetch fallback. */
    private static volatile JSONObject companionGreetings;
    private static volatile boolean greetingFetching;
    private static int greetingCount;
    private static String greetingLast = "";

    private static void cacheGreetings(JSONObject reading) {
        if (reading == null) { return; }
        JSONObject pools = reading.optJSONObject("greetings");
        if (pools != null) {
            companionGreetings = pools;
            JawnLog.append("companion greetings: reading pools");
        }
    }

    private static void refreshCompanionGreetings(final Context context) {
        if (context == null || greetingFetching || companionGreetings != null) { return; }
        greetingFetching = true;
        new Thread(() -> {
            try {
                String raw = managerGet(context, "/manager/sound/wake/companion?state=1");
                cacheGreetings(new JSONObject(raw == null ? "{}" : raw));
            } catch (Throwable ignored) {
            } finally {
                greetingFetching = false;
            }
        }, "jawn-companion-greetings").start();
    }

    private static String greetingLine() {
        java.util.Calendar now = java.util.Calendar.getInstance();
        int hour = now.get(java.util.Calendar.HOUR_OF_DAY);
        String key = hour < 5 ? "tired" : hour < 12 ? "morning"
            : hour < 18 ? "day" : "evening";
        JSONObject pools = companionGreetings;
        JSONArray pool = pools == null ? null : pools.optJSONArray(key);
        JawnLog.append("companion greeting: "
            + (pool == null || pool.length() == 0 ? "fallback " : "pool ")
            + key + " h=" + hour);
        if (pool == null || pool.length() == 0) {
            /* The reading has not landed yet: one house line now, and a
               background fetch so the next tap has the pool. */
            refreshCompanionGreetings(app);
            return hour < 5 ? "Hey." : hour < 12 ? "Morning!"
                : hour < 18 ? "Hey there." : "Evening!";
        }
        greetingCount++;
        String text = pool.optString(Math.floorMod(hour + greetingCount, pool.length()), "Hey.");
        if (text.equals(greetingLast) && pool.length() > 1) {
            text = pool.optString(Math.floorMod(hour + greetingCount + 1, pool.length()), text);
        }
        greetingLast = text;
        return text;
    }

    // ---- the server bubble row (WebUI/GTK parity) ---------------------------

    private static void resetBubbleBaseline() {
        bubbleBaselineSeen = false;
        bubbleBaselineId = "";
    }

    private static void cancelBubbleIdle() {
        if (bubbleIdleTask != null) {
            ui.removeCallbacks(bubbleIdleTask);
            bubbleIdleTask = null;
        }
    }

    private static void armBubbleIdle() {
        cancelBubbleIdle();
        if (bubble == null || !bubbleUnsolicited || bubbleChatOpen
                || bubbleShownId.isEmpty()) { return; }
        bubbleIdleTask = () -> {
            bubbleIdleTask = null;
            if (bubble == null || bubbleChatOpen || !bubbleUnsolicited) { return; }
            if (bubbleShownId.isEmpty()) { return; }
            hideBubble();
        };
        ui.postDelayed(bubbleIdleTask, BUBBLE_IDLE_MS);
    }

    private static void resetBubbleIdle() {
        if (bubble == null || !bubbleUnsolicited || bubbleChatOpen) { return; }
        armBubbleIdle();
    }

    /** The polled bubble row, on the WebUI's cadence. One fetch at a time; a
     *  failed fetch does not set the at-load baseline and retries in 10s. */
    private static void startBubblePoll() {
        if (bubblePoll != null) { return; }
        final int generation = ++bubblePollGeneration;
        Runnable poll = new Runnable() {
            @Override public void run() {
                final Runnable self = this;
                if (bubblePoll != self || generation != bubblePollGeneration) { return; }
                if (web == null || app == null) { bubblePoll = null; return; }
                final Context context = app;
                new Thread(() -> {
                    String raw = managerRequest(context, "/manager/thejawn/bubble", null, 5000);
                    boolean fetched = false;
                    JSONObject line = null;
                    if (raw != null) {
                        try {
                            JSONObject payload = new JSONObject(raw);
                            if (!payload.has("ok") || payload.optInt("ok", 1) == 1
                                    || payload.optBoolean("ok", false)) {
                                fetched = true;
                                if (!payload.isNull("bubble")) {
                                    line = payload.optJSONObject("bubble");
                                }
                            }
                        } catch (Throwable ignored) { }
                    }
                    final boolean ok = fetched;
                    final JSONObject lineObj = line;
                    ui.post(() -> {
                        if (bubblePoll != self || generation != bubblePollGeneration) { return; }
                        if (ok) { applyPolledBubble(lineObj, generation); }
                        long delay = ok
                            ? JawnCompanionBubble.pollDelayMs(bubble != null) : 10000L;
                        ui.postDelayed(self, delay);
                    });
                }, "jawn-companion-bubble").start();
            }
        };
        bubblePoll = poll;
        ui.postDelayed(poll, 1500L);
    }

    private static void stopBubblePoll() {
        bubblePollGeneration++;
        if (bubblePoll != null) {
            ui.removeCallbacks(bubblePoll);
            bubblePoll = null;
        }
    }

    /** Read the face's current character first when an agenda line names the
     *  character that wrote it, so Shuffle cannot put the old voice on screen. */
    private static void applyPolledBubble(final JSONObject bubble, final int generation) {
        if (bubble == null) {
            applyServerBubble(null, "");
            return;
        }
        String kind = bubble.isNull("kind") ? "agenda" : bubble.optString("kind", "agenda");
        String character = bubble.optString("character", "");
        if ("agenda".equals(kind) && !character.isEmpty() && web != null) {
            final WebView page = web;
            String js = "(function(){try{"
                + "var el=document.querySelector('#jawn_companion_overlay');"
                + "var svg=document.querySelector('#jawn_companion_overlay svg');"
                + "var id=svg?String(svg.getAttribute('data-character')||''):'';"
                + "if(!id){id=String((el&&el.getAttribute('data-character'))||'');}"
                + "if(!id&&document.body){id=String(document.body.getAttribute('data-character')||'');}"
                + "return id;}catch(e){return '';}})()";
            try {
                page.evaluateJavascript(js, value -> {
                    if (generation != bubblePollGeneration || web != page) { return; }
                    applyServerBubble(bubble, decodeJsString(value));
                });
                return;
            } catch (Throwable ignored) { }
        }
        applyServerBubble(bubble, "");
    }

    private static void applyServerBubble(JSONObject row, String currentCharacter) {
        if (bubbleCaptureActive) { return; }
        if (row == null) {
            if (!bubbleBaselineSeen) {
                bubbleBaselineSeen = true;
                bubbleBaselineId = "";
            } else {
                bubbleVerdictId = "";
                if (bubble != null) { paintBubble(); }
            }
            return;
        }
        String id = row.optString("id", "").trim();
        String text = row.optString("text", "").trim();
        String kind = row.isNull("kind") ? "agenda" : row.optString("kind", "agenda");
        if (kind.isEmpty()) { kind = "agenda"; }
        String character = row.optString("character", "");
        double ts = row.optDouble("ts", Double.NaN);
        boolean hasUntil = row.has("until") && !row.isNull("until")
            && !row.optString("until", "").isEmpty();
        double until = hasUntil ? row.optDouble("until", Double.NaN) : Double.NaN;
        boolean fresh = JawnCompanionBubble.fresh(ts, hasUntil, until,
            (double) System.currentTimeMillis());
        boolean stale = JawnCompanionBubble.characterStale(kind, character,
            currentCharacter);
        if (!bubbleBaselineSeen) {
            bubbleBaselineSeen = true;
            bubbleBaselineId = "";
            if (!id.isEmpty() && !text.isEmpty() && fresh && !stale) {
                rememberServerBubble(row);
                bubbleBaselineId = id;
            }
            return;
        }
        if (!id.isEmpty() && !text.isEmpty() && fresh && !stale) {
            rememberServerBubble(row);
        } else if (stale) {
            if (!bubbleChatOpen && !bubbleShownId.isEmpty()
                    && bubbleShownId.equals(id)) { hideBubble(); }
            return;
        } else if (!fresh) {
            return;
        }
        if (!JawnCompanionBubble.shouldShowPolled(id, text, fresh, stale,
                bubbleBaselineSeen, bubbleBaselineId, bubbleDismissedId,
                bubbleShownId, bubble != null, bubbleChatOpen)) {
            return;
        }
        showServerBubble(id, text, kind);
    }

    private static void rememberServerBubble(JSONObject bubble) {
        bubbleLineId = bubble.optString("id", "").trim();
        bubbleLineText = bubble.optString("text", "").trim();
        bubbleLineKind = bubble.isNull("kind") ? "agenda"
            : bubble.optString("kind", "agenda");
        if (bubbleLineKind.isEmpty()) { bubbleLineKind = "agenda"; }
        bubbleLineTs = bubble.optDouble("ts", 0);
        if (Double.isNaN(bubbleLineTs) || Double.isInfinite(bubbleLineTs)) {
            bubbleLineTs = 0;
        }
    }

    /** Settle a server line house-wide, like the WebUI/GTK cross. */
    private static void bubbleSeenAck(final String id) {
        final Context context = app;
        if (context == null || id == null || id.isEmpty()) { return; }
        new Thread(() -> {
            String raw = managerPost(context, "/manager/thejawn/bubble/ack",
                "op=seen&id=" + urlEncode(id));
            if (raw == null) { JawnLog.append("companion bubble: seen ack failed"); }
        }, "jawn-companion-bubble-seen").start();
    }

    private static void bubbleVerdict(final String op) {
        final String bid = bubbleShownId;
        if (bid.isEmpty()) { return; }
        final Context context = app;
        if (context == null) { return; }
        cancelBubbleIdle();
        new Thread(() -> {
            String raw = managerPost(context, "/manager/thejawn/bubble/ack",
                "op=" + urlEncode(op) + "&id=" + urlEncode(bid));
            boolean ok = false;
            try {
                JSONObject r = new JSONObject(raw == null ? "{}" : raw);
                ok = r.optInt("ok", 0) == 1 || r.optBoolean("ok", false);
            } catch (Throwable ignored) { }
            final boolean success = ok;
            ui.post(() -> {
                if (!success) { return; }
                if (bid.equals(bubbleShownId)) {
                    hideBubble();
                } else {
                    bubbleDismissedId = bid;
                }
            });
        }, "jawn-companion-bubble-verdict").start();
    }

    /** A chat turn answers the server line under it: settle it everywhere. */
    private static void consumeServerLine() {
        String id = bubbleShownId;
        if (id.isEmpty()) { return; }
        bubbleDismissedId = id;
        bubbleShownId = "";
        bubbleVerdictId = "";
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        bubbleSeenAck(id);
    }

    /** A polled bubble is not focusable; touching its words or entry promotes
     *  it so the keyboard and caret belong to the person, not the poll. */
    private static void promoteBubbleFocus() {
        if (bubble == null || bubbleParams == null || window == null) { return; }
        if ((bubbleParams.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0) {
            focusBubbleInput();
            return;
        }
        bubbleParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        bubbleParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        try {
            window.updateViewLayout(bubble, bubbleParams);
        } catch (Throwable ignored) { }
        focusBubbleInput();
    }

    /** The WebUI's .thejawn_bubble, in a focusable override window. */
    private static void showBubble() {
        if (app == null || window == null) { return; }
        if (bubble != null) {
            startBubbleMirror();
            focusBubbleInput();
            return;
        }
        clearBubbleContext();
        bubbleTextValue = greetingLine();
        bubbleShownId = "";
        bubbleVerdictId = "";
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        buildBubble(true);
    }

    /** A single tap: the last server line when it is newer than the last
     *  exchange, else the greeting/chat, sticky until tapped or closed again. */
    private static void showBubbleForTap() {
        if (app == null || window == null) { return; }
        if (bubble != null) {
            startBubbleMirror();
            focusBubbleInput();
            return;
        }
        clearBubbleCapture();
        clearBubbleContext();
        if (serverLineTappable()) {
            bubbleTextValue = bubbleLineText;
            bubbleShownId = bubbleLineId;
            bubbleVerdictId = JawnCompanionBubble.verdictsFor(bubbleLineKind)
                ? bubbleLineId : "";
            bubbleChatOpen = false;
        } else {
            bubbleTextValue = greetingLine();
            bubbleShownId = "";
            bubbleVerdictId = "";
        }
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        buildBubble(true);
        loadBubbleThread();
        loadBubbleContext();
    }

    private static boolean serverLineTappable() {
        if (bubbleLineText.isEmpty() || bubbleLineId.isEmpty()) { return false; }
        return bubbleExchangeAt == 0L || bubbleLineTs <= 0
            || bubbleLineTs >= bubbleExchangeAt;
    }

    /** A polled server line: unsolicited, so it takes no caret/keyboard and
     *  idle-hides unless touched. */
    private static void showServerBubble(String id, String text, String kind) {
        if (app == null || window == null) { return; }
        if (bubbleCaptureActive) { return; }
        clearBubbleContext();
        bubbleShownId = id;
        bubbleVerdictId = JawnCompanionBubble.verdictsFor(kind) ? id : "";
        bubbleTextValue = text;
        bubbleChatOpen = false;
        bubbleUnsolicited = true;
        if (bubble == null) {
            buildBubble(false);
        } else {
            paintBubble();
        }
        armBubbleIdle();
    }

    /** Build the WebUI's .thejawn_bubble in an override window; focusInput is
     *  false for a polled line, so it does not steal focus or raise the IME. */
    private static void buildBubble(boolean focusInput) {
        // bubbleYouValue / bubbleReplyValue / bubbleChatOpen deliberately
        // survive a close: reopening brings the same exchange back, like the
        // WebUI bubble. They start empty on a fresh process.
        bubbleBusy = false;
        bubbleSide = "above";

        int[] usable = screen(app);
        // The face stays where he was left, top relocation gone: placeBubble
        // hangs the bubble right beside him, and while the soft keyboard is
        // up it anchors the bubble just above the keyboard instead (see the
        // IME clamp there), which is where his Ask entry has to be typed.
        int cardW = Math.min(dp(app, 300), Math.max(dp(app, 120), usable[0] - dp(app, 16)));
        bubbleCardWidth = cardW;

        BubbleFrame root = new BubbleFrame(app);
        final Context context = app;
        root.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) { return; }
                int inset = dp(context, 1);
                outline.setRoundRect(
                    view.getPaddingLeft() + inset,
                    view.getPaddingTop() + inset,
                    w - view.getPaddingRight() - inset,
                    h - view.getPaddingBottom() - inset,
                    dp(context, 12));
            }
        });
        root.setElevation(dp(app, 6));

        LinearLayout content = new LinearLayout(app);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(app, 13), dp(app, 11), dp(app, 13), dp(app, 11));

        LinearLayout top = new LinearLayout(app);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        bubbleOpen = bubbleIcon("\u2922", "Open the Guide chat");
        bubbleOpen.setOnClickListener(v -> {
            String bid = bubbleShownId;
            voiceConverse = false;
            hideBubble();
            if (!bid.isEmpty()) { bubbleSeenAck(bid); }
            togglePanel();
        });
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(dp(app, 24), dp(app, 24));
        top.addView(bubbleOpen, openLp);
        bubbleClose = bubbleIcon("\u00d7", "Dismiss");
        bubbleClose.setOnClickListener(v -> {
            String bid = bubbleShownId;
            hideBubble();
            if (!bid.isEmpty()) { bubbleSeenAck(bid); }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(app, 24), dp(app, 24));
        closeLp.leftMargin = dp(app, 4);
        top.addView(bubbleClose, closeLp);
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        topLp.bottomMargin = dp(app, 5);
        content.addView(top, topLp);

        bubbleContextRow = new LinearLayout(app);
        bubbleContextRow.setOrientation(LinearLayout.VERTICAL);
        bubbleContextRow.setVisibility(View.GONE);
        bubbleContextLabel = new TextView(app);
        bubbleContextLabel.setTextColor(COL_MUTED);
        bubbleContextLabel.setTextSize(12);
        bubbleContextLabel.setPadding(dp(app, 2), dp(app, 2), dp(app, 2), dp(app, 2));
        bubbleContextRow.addView(bubbleContextLabel, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        HorizontalScrollView contextScroll = new HorizontalScrollView(app);
        contextScroll.setHorizontalScrollBarEnabled(false);
        bubbleContextChips = new LinearLayout(app);
        bubbleContextChips.setOrientation(LinearLayout.HORIZONTAL);
        bubbleContextChips.setGravity(Gravity.CENTER_VERTICAL);
        contextScroll.addView(bubbleContextChips, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleContextRow.addView(contextScroll, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleContextResult = new TextView(app);
        bubbleContextResult.setTextColor(COL_INK);
        bubbleContextResult.setTextSize(13);
        bubbleContextResult.setLineSpacing(dp(app, 2), 1f);
        bubbleContextResult.setPadding(dp(app, 2), dp(app, 2), dp(app, 2), dp(app, 2));
        bubbleContextResult.setVisibility(View.GONE);
        bubbleContextRow.addView(bubbleContextResult, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleSuggestionsBox = new LinearLayout(app);
        bubbleSuggestionsBox.setOrientation(LinearLayout.VERTICAL);
        bubbleSuggestionsBox.setVisibility(View.GONE);
        bubbleContextRow.addView(bubbleSuggestionsBox, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams contextLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        contextLp.bottomMargin = dp(app, 5);
        content.addView(bubbleContextRow, contextLp);

        bubbleText = new TextView(app);
        bubbleText.setTextColor(COL_INK);
        bubbleText.setTextSize(13);
        bubbleText.setLineSpacing(dp(app, 2), 1f);
        bubbleText.setText(bubbleTextValue);
        bubbleText.setOnClickListener(v -> promoteBubbleFocus());
        content.addView(bubbleText, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        int maxBubble = Math.max(dp(app, 48), Math.round((cardW - dp(app, 26)) * 0.86f));
        bubbleChat = new LinearLayout(app);
        bubbleChat.setOrientation(LinearLayout.VERTICAL);
        // The exchange before the last pair, above it (like the WebUI).
        bubbleYouPrev = bubbleLine(COL_YOU);
        bubbleYouPrev.setMaxWidth(maxBubble);
        bubbleYouPrev.setGravity(Gravity.END);
        LinearLayout.LayoutParams youPrevLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        youPrevLp.gravity = Gravity.END;
        bubbleChat.addView(bubbleYouPrev, youPrevLp);
        bubbleReplyPrev = bubbleLine(COL_THEM);
        bubbleReplyPrev.setMaxWidth(maxBubble);
        LinearLayout.LayoutParams replyPrevLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        replyPrevLp.gravity = Gravity.START;
        replyPrevLp.topMargin = dp(app, 4);
        bubbleChat.addView(bubbleReplyPrev, replyPrevLp);
        bubbleYou = bubbleLine(COL_YOU);
        bubbleYou.setMaxWidth(maxBubble);
        bubbleYou.setGravity(Gravity.END);
        LinearLayout.LayoutParams youLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        youLp.gravity = Gravity.END;
        bubbleChat.addView(bubbleYou, youLp);
        bubbleReply = bubbleLine(COL_THEM);
        bubbleReply.setMaxWidth(maxBubble);
        LinearLayout.LayoutParams replyLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        replyLp.gravity = Gravity.START;
        replyLp.topMargin = dp(app, 4);
        bubbleChat.addView(bubbleReply, replyLp);
        bubbleChatScroll = new MaxHeightScrollView(app,
            Math.max(dp(app, 80), Math.round(display(app)[1] * 0.4f)));
        bubbleChatScroll.addView(bubbleChat, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleChatScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams chatLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chatLp.bottomMargin = dp(app, 6);
        content.addView(bubbleChatScroll, chatLp);

        bubbleCaptureScroll = new HorizontalScrollView(app);
        bubbleCaptureScroll.setHorizontalScrollBarEnabled(false);
        bubbleCaptureActions = new LinearLayout(app);
        bubbleCaptureActions.setOrientation(LinearLayout.HORIZONTAL);
        bubbleCaptureActions.setGravity(Gravity.CENTER_VERTICAL);
        addBubbleChip(bubbleCaptureActions, T("Read"), v -> runCaptureAction("read"));
        addBubbleChip(bubbleCaptureActions, T("Copy"), v -> runCaptureAction("copy"));
        addBubbleChip(bubbleCaptureActions, T("Screenshot"), v -> runCaptureAction("screenshot"));
        addBubbleChip(bubbleCaptureActions, T("Translate"), v -> runCaptureAction("translate"));
        addBubbleChip(bubbleCaptureActions, T("Detect"), v -> runCaptureAction("detect"));
        bubbleCaptureScroll.addView(bubbleCaptureActions, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleCaptureScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams captureLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        captureLp.topMargin = dp(app, 5);
        captureLp.bottomMargin = dp(app, 5);
        content.addView(bubbleCaptureScroll, captureLp);

        bubbleShotPanel = new LinearLayout(app);
        bubbleShotPanel.setOrientation(LinearLayout.VERTICAL);
        bubbleShotPanel.setVisibility(View.GONE);
        bubbleShotApp = new EditText(app);
        bubbleShotApp.setHint(T("App name (blank for Camera)"));
        bubbleShotApp.setHintTextColor(COL_MUTED);
        bubbleShotApp.setTextColor(COL_INK);
        bubbleShotApp.setTextSize(12);
        bubbleShotApp.setSingleLine(true);
        bubbleShotApp.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bubbleShotApp.setBackground(roundedBackground(COL_PANEL_2, 8f, COL_LINE, 1f));
        bubbleShotApp.setPadding(dp(app, 8), dp(app, 4), dp(app, 8), dp(app, 4));
        bubbleShotApp.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                if (bubbleShotSettingText) { return; }
                bubbleShotSelectedApp = "";
                scheduleShotSuggestions();
            }
        });
        bubbleShotPanel.addView(bubbleShotApp, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleShotSuggestions = new LinearLayout(app);
        bubbleShotSuggestions.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sugLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        sugLp.topMargin = dp(app, 3);
        bubbleShotPanel.addView(bubbleShotSuggestions, sugLp);
        LinearLayout shotButtons = new LinearLayout(app);
        shotButtons.setOrientation(LinearLayout.HORIZONTAL);
        shotButtons.setGravity(Gravity.CENTER_VERTICAL);
        TextView saveShot = bubbleAction(T("Save"));
        saveShot.setOnClickListener(v -> saveCaptureScreenshot());
        shotButtons.addView(saveShot, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView cancelShot = bubbleAction(T("Cancel"));
        cancelShot.setOnClickListener(v -> hideShotChooser());
        LinearLayout.LayoutParams cancelShotLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        cancelShotLp.leftMargin = dp(app, 4);
        shotButtons.addView(cancelShot, cancelShotLp);
        LinearLayout.LayoutParams shotButtonsLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        shotButtonsLp.topMargin = dp(app, 4);
        bubbleShotPanel.addView(shotButtons, shotButtonsLp);
        LinearLayout.LayoutParams shotPanelLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        shotPanelLp.bottomMargin = dp(app, 4);
        content.addView(bubbleShotPanel, shotPanelLp);

        bubbleInput = new EditText(app);
        bubbleInput.setHint("Ask Jawn\u2026");
        bubbleInput.setHintTextColor(COL_MUTED);
        bubbleInput.setTextColor(COL_INK);
        bubbleInput.setTextSize(13);
        bubbleInput.setSingleLine(true);
        bubbleInput.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bubbleInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        bubbleInput.setBackground(roundedBackground(COL_PANEL_2, 8f, COL_LINE, 1f));
        bubbleInput.setPadding(dp(app, 8), dp(app, 4), dp(app, 8), dp(app, 4));
        bubbleInput.setMinHeight(dp(app, 28));
        bubbleInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_NULL) {
                // Only consume the IME action when a question really went
                // out; an empty entry must not swallow the key.
                return sendBubble();
            }
            return false;
        });
        bubbleInput.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) { promoteBubbleFocus(); }
            return false;
        });
        bubbleInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                resetBubbleIdle();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        // Ask beside the entry, not under it; verdicts stay in the row below.
        // With words typed it sends them; empty, it is a one-shot voice
        // listener (the ring shows while it hears, the phrase goes through
        // the bubble's own send path, and it stops). Double-tap is the
        // conversational form that keeps listening after each answer.
        bubbleAsk = bubbleAction("Ask");
        bubbleAsk.setOnClickListener(v -> {
            String typed = bubbleInput == null ? ""
                : bubbleInput.getText().toString().trim();
            boolean hearing = voiceRequested || voiceListening || voiceFallback;
            if (hearing && typed.isEmpty()) {
                stopNativeListening();
                return;
            }
            if (!typed.isEmpty()) {
                sendBubble();
                return;
            }
            voiceConverse = false;
            startNativeListening();
        });
        LinearLayout composer = new LinearLayout(app);
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        composer.addView(bubbleInput, inputLp);
        LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        askLp.leftMargin = dp(app, 4);
        composer.addView(bubbleAsk, askLp);
        LinearLayout.LayoutParams composerLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        composerLp.topMargin = dp(app, 6);
        content.addView(composer, composerLp);
        bubbleComposer = composer;

        bubbleActions = new LinearLayout(app);
        bubbleActions.setOrientation(LinearLayout.HORIZONTAL);
        bubbleActions.setGravity(Gravity.CENTER_VERTICAL);
        bubbleMore = bubbleAction("More like this");
        bubbleMore.setVisibility(View.GONE);
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bubbleActions.addView(bubbleMore, moreLp);
        bubbleLess = bubbleAction("Less often");
        bubbleLess.setVisibility(View.GONE);
        LinearLayout.LayoutParams lessLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lessLp.leftMargin = dp(app, 4);
        bubbleActions.addView(bubbleLess, lessLp);
        // Thumbs mirror More/Less like the WebUI (hidden with them here).
        bubbleUp = bubbleAction("👍");
        bubbleUp.setVisibility(View.GONE);
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        upLp.leftMargin = dp(app, 4);
        bubbleActions.addView(bubbleUp, upLp);
        bubbleDown = bubbleAction("👎");
        bubbleDown.setVisibility(View.GONE);
        LinearLayout.LayoutParams downLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        downLp.leftMargin = dp(app, 4);
        bubbleActions.addView(bubbleDown, downLp);
        // Verdicts are the WebUI's quick replies: thumbs mirror More/Less.
        bubbleMore.setOnClickListener(v -> bubbleVerdict("accept"));
        bubbleLess.setOnClickListener(v -> bubbleVerdict("dismiss"));
        bubbleUp.setOnClickListener(v -> bubbleVerdict("accept"));
        bubbleDown.setOnClickListener(v -> bubbleVerdict("dismiss"));
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(app, 6);
        content.addView(bubbleActions, actionsLp);

        BubbleScrollView scroll = new BubbleScrollView(app);
        scroll.addView(content, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        bubbleScroll = scroll;
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (bubble == v && (r - l != or - ol || b - t != ob - ot)) {
                schedulePlaceBubble();
            }
        });
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                int next = insets.isVisible(android.view.WindowInsets.Type.ime())
                    ? insets.getInsets(android.view.WindowInsets.Type.ime()).bottom : 0;
                if (next != bubbleImeHeight) {
                    bubbleImeHeight = next;
                    onManagerIme(bubbleImeHeight);
                    if (bubble == v) { schedulePlaceBubble(); }
                }
                return insets;
            });
        }
        int bubbleFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        // A polled line must not take key focus or raise the keyboard; a
        // tap on its text or entry promotes it (promoteBubbleFocus).
        if (!focusInput) { bubbleFlags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE; }
        bubbleParams = new WindowManager.LayoutParams(
            cardW, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            bubbleFlags,
            PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.START;
        bubbleParams.x = dp(app, 8);
        bubbleParams.y = topInset(app) + dp(app, 8);
        bubbleParams.softInputMode = focusInput
            ? (WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            : WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        try {
            window.addView(root, bubbleParams);
            bubble = root;
            bubbleContent = content;
            if (Build.VERSION.SDK_INT >= 30) {
                try { root.requestApplyInsets(); } catch (Throwable ignored) { }
            }
            paintBubble();
            root.post(() -> {
                if (bubble != root) { return; }
                placeBubble();
                startBubbleMirror();
                if (focusInput) { focusBubbleInput(); }
            });
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no bubble: " + t);
            bubble = null;
            bubbleContent = null;
        }
    }

    private static void focusBubbleInput() {
        if (bubbleInput == null) { return; }
        bubbleInput.requestFocus();
        showKeyboard(bubbleInput);
        // The IME only comes up for a focused window; retry once posted so
        // opening the bubble always raises the soft keyboard.
        bubbleInput.post(() -> {
            if (bubbleInput != null && bubbleInput.hasFocus()) { showKeyboard(bubbleInput); }
        });
    }

    private static void hideBubble() {
        bubbleGuideGeneration++;
        bubbleThreadGeneration++;
        stopGuidePoll();
        stopBubbleMirror();
        cancelBubbleIdle();
        clearBubbleCapture();
        clearBubbleContext();
        if (!bubbleShownId.isEmpty()) { bubbleDismissedId = bubbleShownId; }
        bubbleShownId = "";
        bubbleVerdictId = "";
        bubbleUnsolicited = false;
        if (bubble != null) {
            hideKeyboard(bubble);
            if (window != null) {
                try { window.removeView(bubble); } catch (Throwable ignored) { }
            }
        }
        bubble = null;
        bubbleContent = null;
        bubbleText = null;
        bubbleChatScroll = null;
        bubbleChat = null;
        bubbleYou = null;
        bubbleReply = null;
        bubbleYouPrev = null;
        bubbleReplyPrev = null;
        bubbleOpen = null;
        bubbleClose = null;
        bubbleActions = null;
        bubbleAsk = null;
        bubbleMore = null;
        bubbleLess = null;
        bubbleUp = null;
        bubbleDown = null;
        bubbleInput = null;
        bubbleComposer = null;
        bubbleCaptureScroll = null;
        bubbleCaptureActions = null;
        bubbleShotPanel = null;
        bubbleShotApp = null;
        bubbleShotSuggestions = null;
        bubbleContextRow = null;
        bubbleContextLabel = null;
        bubbleContextResult = null;
        bubbleContextChips = null;
        bubbleSuggestionsBox = null;
        bubbleScroll = null;
        bubbleParams = null;
        bubbleTextValue = "";
        // The last exchange (you / reply / chat-open) stays for the next
        // opening; only the view and its transient busy state go away.
        bubbleBusy = false;
        bubbleImeHeight = 0;
        if (listeningUnderstood) { hideListeningRing(); }
    }

    private static void paintBubble() {
        if (bubble == null) { return; }
        boolean capture = bubbleCaptureActive;
        if (bubbleText != null) {
            bubbleText.setText(bubbleTextValue);
            bubbleText.setVisibility(capture || !bubbleChatOpen ? View.VISIBLE : View.GONE);
        }
        if (bubbleChatScroll != null) {
            bubbleChatScroll.setVisibility(!capture && bubbleChatOpen ? View.VISIBLE : View.GONE);
        }
        if (bubbleCaptureScroll != null) {
            bubbleCaptureScroll.setVisibility(capture ? View.VISIBLE : View.GONE);
        }
        if (bubbleShotPanel != null && !capture) {
            bubbleShotPanel.setVisibility(View.GONE);
        }
        if (bubbleComposer != null) {
            bubbleComposer.setVisibility(capture ? View.GONE : View.VISIBLE);
        }
        boolean showContext = !capture && !bubbleUnsolicited && bubbleContextActive;
        if (bubbleContextRow != null) {
            bubbleContextRow.setVisibility(showContext ? View.VISIBLE : View.GONE);
        }
        if (bubbleYou != null) {
            bubbleYou.setText(bubbleYouValue);
            bubbleYou.setVisibility(bubbleYouValue.trim().isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (bubbleReply != null) {
            bubbleReply.setText(bubbleReplyValue);
            bubbleReply.setVisibility(bubbleReplyValue.trim().isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (bubbleYouPrev != null) {
            bubbleYouPrev.setText(bubbleYouPrevValue);
            bubbleYouPrev.setVisibility(bubbleYouPrevValue.trim().isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (bubbleReplyPrev != null) {
            bubbleReplyPrev.setText(bubbleReplyPrevValue);
            bubbleReplyPrev.setVisibility(bubbleReplyPrevValue.trim().isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (bubbleInput != null) {
            bubbleInput.setVisibility(capture ? View.GONE : View.VISIBLE);
        }
        if (bubbleActions != null) {
            bubbleActions.setVisibility(capture ? View.GONE : View.VISIBLE);
        }
        boolean verdicts = !capture && !bubbleChatOpen && !bubbleVerdictId.isEmpty();
        if (bubbleMore != null) { bubbleMore.setVisibility(verdicts ? View.VISIBLE : View.GONE); }
        if (bubbleLess != null) { bubbleLess.setVisibility(verdicts ? View.VISIBLE : View.GONE); }
        if (bubbleUp != null) { bubbleUp.setVisibility(verdicts ? View.VISIBLE : View.GONE); }
        if (bubbleDown != null) { bubbleDown.setVisibility(verdicts ? View.VISIBLE : View.GONE); }
        // Ask is never disabled: while a turn is thinking, tapping it (or
        // the IME send key) sends the new question and supersedes the old
        // one, so a slow Guide can never lock the composer.
        if (bubbleAsk != null) { bubbleAsk.setEnabled(true); }
        if (bubbleChatScroll != null) {
            bubbleChatScroll.post(() -> {
                if (bubbleChatScroll != null) { bubbleChatScroll.fullScroll(View.FOCUS_DOWN); }
            });
        }
        schedulePlaceBubble();
    }

    /** Coalesce placement passes: a layout or insets callback runs once after
     *  the frame instead of re-entering placement from inside layout, which
     *  made the bubble flash while the keyboard resized it. */
    private static void schedulePlaceBubble() {
        if (bubblePlacePosted) { return; }
        bubblePlacePosted = true;
        ui.post(() -> {
            bubblePlacePosted = false;
            placeBubble();
        });
    }

    /** Place the bubble on the WebUI's preferred side of the face, with the
     *  tail pointing at his mouth; stay on the glass if no side fully fits.
     *  While the soft keyboard/IME is up the bubble leaves his side and takes
     *  the same fixed strip the WebUI's lifted search row uses: full width
     *  across the glass, its foot on the keyboard top edge and no tail, so the
     *  resizing glass no longer makes it flash. When the keys go it returns to
     *  its 300dp panel beside his face. */
    private static void placeBubble() {
        if (bubble == null || bubbleParams == null || app == null || params == null) { return; }
        int h = bubble.getHeight();
        if (h <= 0) { return; }
        int[] usable = screen(app);
        // A fixed content width keeps the side choice and text wrapping stable
        // while the tail padding moves between sides; measuring it from the
        // window instead fed a resize loop during the keyboard animation.
        int cardW = Math.min(dp(app, 300), Math.max(dp(app, 120), usable[0] - dp(app, 16)));
        int cardH = h - bubble.getPaddingTop() - bubble.getPaddingBottom();
        if (cardW <= 0 || cardH <= 0) { return; }
        int topEdge = topInset(app);
        int leftEdge = dp(app, 8);
        int topMargin = topEdge + dp(app, 8);
        int rightEdge = usable[0] - dp(app, 8);
        int bottomEdge = topEdge + usable[1] - dp(app, 8);
        // While the soft keyboard is up, the usable glass ends at its top:
        // the bubble anchors to the keyboard's top edge as a fixed strip
        // instead of chasing a beside-the-face spot under the keys.
        int ime = bubbleImeHeight > 0 ? bubbleImeHeight : imeHeightPx(app);
        if (ime > 0) {
            int keyboardTop = display(app)[1] - ime;
            int anchorMargin = dp(app, 10);
            cardW = JawnCompanionBubble.bubbleAnchoredWidth(usable[0], anchorMargin);
            bottomEdge = keyboardTop;
            if (bubbleScroll != null) {
                int cap = JawnCompanionBubble.bubbleMaxContent(topMargin, bottomEdge, dp(app, 120))
                    - dp(app, 14);
                if (bubbleScroll.setMaxHeight(cap)) {
                    bubbleScroll.requestLayout();
                    schedulePlaceBubble();
                }
            }
            int cardLeft = Math.max(0, Math.min(anchorMargin, Math.max(0, usable[0] - cardW)));
            int cardTop = JawnCompanionBubble.bubbleAnchoredTop(keyboardTop, cardH, topMargin);
            bubbleSide = "none";
            bubble.setTail("none", 0);
            int displayW = display(app)[0];
            int winX = Math.max(0, Math.min(cardLeft, Math.max(0, displayW - cardW)));
            int winY = Math.max(0, cardTop);
            boolean changed = bubbleParams.width != cardW
                || bubbleParams.x != winX || bubbleParams.y != winY;
            bubbleParams.width = cardW;
            bubbleParams.x = winX;
            bubbleParams.y = winY;
            try {
                if (changed) { window.updateViewLayout(bubble, bubbleParams); }
                else { bubble.invalidate(); }
            } catch (Throwable ignored) { }
            return;
        }
        if (bubbleScroll != null) {
            int cap = JawnCompanionBubble.bubbleMaxContent(topMargin, bottomEdge, dp(app, 120))
                - dp(app, 14);
            if (bubbleScroll.setMaxHeight(cap)) {
                bubbleScroll.requestLayout();
                schedulePlaceBubble();
            }
        }
        int gap = dp(app, 12);
        int faceX = params.x;
        int faceY = params.y;
        int faceW = params.width;
        int faceH = params.height;
        int rightLeft = faceX + faceW + gap;
        int leftLeft = faceX - cardW - gap;
        int aboveTop = faceY - cardH - gap;
        int belowTop = faceY + faceH + gap;
        boolean rightFits = rightLeft + cardW <= rightEdge;
        boolean leftFits = leftLeft >= leftEdge;
        boolean aboveFits = aboveTop >= topMargin;
        boolean belowFits = belowTop + cardH <= bottomEdge;
        String side;
        int cardLeft;
        int cardTop;
        if (rightFits) {
            side = "right";
            cardLeft = rightLeft;
            cardTop = faceY + faceH / 2 - cardH / 2;
        }
        else if (leftFits) {
            side = "left";
            cardLeft = leftLeft;
            cardTop = faceY + faceH / 2 - cardH / 2;
        }
        else if (aboveFits) {
            side = "above";
            cardLeft = faceX + faceW / 2 - cardW / 2;
            cardTop = aboveTop;
        }
        else if (belowFits) {
            side = "below";
            cardLeft = faceX + faceW / 2 - cardW / 2;
            cardTop = belowTop;
        }
        else {
            side = "right";
            cardLeft = rightLeft;
            cardTop = faceY + faceH / 2 - cardH / 2;
        }
        cardLeft = Math.max(leftEdge, Math.min(cardLeft, rightEdge - cardW));
        cardTop = Math.max(topMargin, Math.min(cardTop, bottomEdge - cardH));
        float arrow;
        if ("right".equals(side) || "left".equals(side)) {
            arrow = (faceY + faceH * 0.62f) - cardTop;
        }
        else {
            arrow = (faceX + faceW / 2f) - cardLeft;
        }
        int tail = dp(app, 14);
        int tailLeft = "right".equals(side) ? tail : 0;
        int tailRight = "left".equals(side) ? tail : 0;
        int tailTop = "below".equals(side) ? tail : 0;
        bubbleSide = side;
        bubble.setTail(side, arrow);
        int winW = cardW + tailLeft + tailRight;
        int winX = cardLeft - tailLeft;
        int winY = cardTop - tailTop;
        int displayW = display(app)[0];
        winX = Math.max(0, Math.min(winX, Math.max(0, displayW - winW)));
        winY = Math.max(0, winY);
        boolean changed = bubbleParams.width != winW
            || bubbleParams.x != winX || bubbleParams.y != winY;
        bubbleParams.width = winW;
        bubbleParams.x = winX;
        bubbleParams.y = winY;
        try {
            if (changed) { window.updateViewLayout(bubble, bubbleParams); }
            else { bubble.invalidate(); }
        } catch (Throwable ignored) { }
    }

    private static Runnable bubbleGuidePoll;
    private static Runnable bubbleGuideWatchdog;
    private static Runnable bubbleGuideHint;
    private static String bubbleGuideSaid = "";
    private static WebView bubbleGuidePage;
    private static long bubbleGuideDeadline;
    // Every send (and hide) bumps this. Polls, watchdogs and native replies
    // carry the generation they started with and are dropped when it no
    // longer matches, so a superseded turn can never paint over a newer one
    // or leave the bubble stuck in Thinking.
    private static int bubbleGuideGeneration;

    /** Send the typed question. True when one went out. A send while a turn
     *  is still thinking supersedes it: the page's own sequence discards the
     *  old turn, and the generation discards any native reply still in flight. */
    private static boolean sendBubble() {
        if (bubbleInput == null) { return false; }
        String said = bubbleInput.getText().toString().trim();
        if (said.isEmpty()) { return false; }
        clearBubbleCapture();
        clearBubbleContext();
        bubbleThreadGeneration++;
        consumeServerLine();
        bubbleExchangeAt = System.currentTimeMillis();
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        final int generation = ++bubbleGuideGeneration;
        if (bubbleBusy) {
            JawnLog.append("companion guide: new question supersedes the thinking turn");
        }
        stopGuidePoll();
        bubbleInput.setText("");
        // Shift the showing exchange up: the bubble keeps the pair before last.
        if (!bubbleYouValue.trim().isEmpty()) {
            bubbleYouPrevValue = bubbleYouValue;
            bubbleReplyPrevValue = bubbleReplyValue;
        }
        bubbleYouValue = said;
        bubbleReplyValue = "Thinking\u2026";
        bubbleChatOpen = true;
        bubbleBusy = true;
        paintBubble();
        final Context context = app;
        final WebView page = managerPage;
        // The still-thinking hint and the hard watchdog are posted before any
        // page or network work, so they fire even when a callback never does.
        bubbleGuideHint = () -> {
            if (generation != bubbleGuideGeneration || bubble == null || !bubbleBusy) { return; }
            if (bubbleReplyValue.startsWith("Thinking")) {
                bubbleReplyValue = "Still thinking\u2026 You can type a new "
                    + "question and tap Ask \u2014 it replaces this one.";
                paintBubble();
            }
        };
        bubbleGuideWatchdog = () -> {
            if (generation != bubbleGuideGeneration) { return; }
            JawnLog.append("companion guide: watchdog ended a stranded turn");
            cancelPageBubbleTurn();
            finishGuide("The Guide is taking too long. Type a new question, "
                + "or tap \u2922 to open the conversation.", generation, false);
        };
        ui.postDelayed(bubbleGuideHint, 8000L);
        ui.postDelayed(bubbleGuideWatchdog, 40000L);
        new Thread(() -> {
            String model = managerGuideModel(context);
            ui.post(() -> {
                if (generation != bubbleGuideGeneration || bubble == null) { return; }
                if (page == null) {
                    startAskGuideNative(context, said, model, generation);
                    return;
                }
                String js = "(function(){try{"
                    + "window.jawnosCompanionGuideModel=" + JSONObject.quote(model) + ";"
                    + "if(typeof thejawnBubbleSend!=='function'){return 'no';}"
                    + "if(typeof thejawnBubbleChatClear==='function'){thejawnBubbleChatClear();}"
                    + "thejawnBubbleSend(" + JSONObject.quote(said) + ");"
                    + "return 'ok';}catch(e){return 'err';}})()";
                try {
                    page.evaluateJavascript(js, value -> {
                        if (generation != bubbleGuideGeneration || bubble == null) { return; }
                        if (value != null && value.contains("ok")) {
                            startGuidePoll(page, said, generation);
                        }
                        else {
                            startAskGuideNative(context, said, model, generation);
                        }
                    });
                } catch (Throwable t) {
                    startAskGuideNative(context, said, model, generation);
                }
            });
        }, "jawn-companion-guide").start();
        return true;
    }

    /** Ends the page bubble turn this overlay started, by moving its
     *  sequence past the in-flight turn: late replies check the sequence
     *  and discard themselves. */
    private static void cancelPageBubbleTurn() {
        WebView page = bubbleGuidePage != null ? bubbleGuidePage : managerPage;
        if (page == null) { return; }
        try {
            page.evaluateJavascript(
                "(function(){try{thejawnBubbleChatSeq++;}catch(e){}})()", null);
        } catch (Throwable ignored) { }
    }

    /** The page's own bubble turn has the full Guide: model, context, actions
     *  and the in-place chat. The native bubble only reads the reply it writes. */
    private static String bubbleGuideLastText = "";
    private static int bubbleGuideStable;

    private static void startGuidePoll(WebView page, String said, int generation) {
        bubbleGuideSaid = said;
        bubbleGuideLastText = "";
        bubbleGuideStable = 0;
        bubbleGuidePage = page;
        bubbleGuideDeadline = System.currentTimeMillis() + 50000L;
        bubbleGuidePoll = new Runnable() {
            @Override public void run() {
                if (generation != bubbleGuideGeneration) { return; }
                if (bubble == null || bubbleGuidePage == null) {
                    bubbleGuidePoll = null;
                    return;
                }
                if (System.currentTimeMillis() > bubbleGuideDeadline) {
                    cancelPageBubbleTurn();
                    finishGuide("The Guide did not answer. Type a new question, "
                        + "or tap \u2922 to open the conversation.", generation, false);
                    return;
                }
                try {
                    bubbleGuidePage.evaluateJavascript(
                        "(function(){var el=document.querySelector('#thejawn_companion .thejawn_bubble_chat .thejawn_bubble_reply');"
                            + "return el?el.textContent:'';})()",
                        value -> {
                            if (generation != bubbleGuideGeneration || bubble == null) { return; }
                            if (System.currentTimeMillis() > bubbleGuideDeadline) {
                                cancelPageBubbleTurn();
                                finishGuide("The Guide did not answer. Type a new "
                                    + "question, or tap \u2922 to open the conversation.", generation, false);
                                return;
                            }
                            String text = decodeJsString(value);
                            // A multi-step turn paints intermediate replies
                            // (a tool's friendly line) before the next step
                            // runs, so the first text is not the end: paint
                            // it live and only settle once the same reply
                            // holds across three polls.
                            if (!text.isEmpty() && !text.contains("Thinking")) {
                                if (!bubbleYouValue.trim().equals(said)) {
                                    // The mirror has moved the bubble to a
                                    // newer question (panel side): this
                                    // poll's text belongs to the old one.
                                    // Yield quietly — no paint, no timeout
                                    // message over the live exchange.
                                    bubbleBusy = false;
                                    stopGuidePoll();
                                    return;
                                }
                                if (text.equals(bubbleGuideLastText)) {
                                    if (++bubbleGuideStable >= 2) {
                                        finishGuide(text, generation, true);
                                        return;
                                    }
                                }
                                else {
                                    bubbleGuideLastText = text;
                                    bubbleGuideStable = 0;
                                    bubbleReplyValue = text;
                                    bubbleChatOpen = true;
                                    paintBubble();
                                }
                                ui.postDelayed(bubbleGuidePoll, 600);
                            }
                            else {
                                bubbleGuideLastText = "";
                                bubbleGuideStable = 0;
                                ui.postDelayed(bubbleGuidePoll, 600);
                            }
                        });
                } catch (Throwable t) {
                    ui.postDelayed(bubbleGuidePoll, 600);
                }
            }
        };
        ui.postDelayed(bubbleGuidePoll, 600);
    }

    private static void stopGuidePoll() {
        if (bubbleGuidePoll != null) {
            ui.removeCallbacks(bubbleGuidePoll);
            bubbleGuidePoll = null;
        }
        if (bubbleGuideWatchdog != null) {
            ui.removeCallbacks(bubbleGuideWatchdog);
            bubbleGuideWatchdog = null;
        }
        if (bubbleGuideHint != null) {
            ui.removeCallbacks(bubbleGuideHint);
            bubbleGuideHint = null;
        }
        bubbleGuidePage = null;
        bubbleGuideSaid = "";
    }

    private static void finishGuide(String reply, int generation, boolean relisten) {
        if (generation != bubbleGuideGeneration) { return; }
        stopGuidePoll();
        if (bubble == null) { return; }
        bubbleReplyValue = reply == null ? "" : reply;
        bubbleChatOpen = true;
        bubbleExchangeAt = System.currentTimeMillis();
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        bubbleBusy = false;
        paintBubble();
        // Converse (double tap) reopens the mic the moment its answer has
        // settled, exactly as the panel does; one-shot turns just rest.
        if (relisten && voiceConverse && bubble != null) {
            startNativeListening();
            return;
        }
        hideListeningRing();
        if (bubbleInput != null) { bubbleInput.requestFocus(); }
    }

    // ---- the live bubble mirror -------------------------------------------
    // While the bubble stands open it mirrors the conversation wherever it
    // is actually happening: the page bubble's own pair, or the Guide
    // panel's last user/guide lines when the panel is the one talking.
    // The turn poll above ends a turn; the mirror does not — it keeps
    // painting every change (each tool step, each streamed line, each
    // panel follow-up) until the bubble closes.
    private static Runnable bubbleMirrorPoll;
    // Last reply text/index each source showed. A source is only painted
    // when its REPLY changes: the panel appends the person's line a beat
    // before the guide's, so a pair-change test alone would paint the
    // previous answer under the new question — the repeat users saw.
    private static String mirrorLastPageReply = "";
    private static String mirrorLastPanelReply = "";
    private static int mirrorLastPanelGuideIdx = -1;
    private static String mirrorLastPanelUser = "";

    private static void startBubbleMirror() {
        if (bubbleMirrorPoll != null) { return; }
        bubbleMirrorPoll = new Runnable() {
            @Override public void run() {
                if (bubble == null) {
                    bubbleMirrorPoll = null;
                    return;
                }
                WebView page = managerPage;
                if (page == null) {
                    ui.postDelayed(bubbleMirrorPoll, 900);
                    return;
                }
                String js = "(function(){try{var out={};"
                    + "var b=document.querySelector('#thejawn_companion .thejawn_bubble_chat');"
                    + "out.byou=b?((b.querySelector('.thejawn_bubble_you')||{}).textContent||''):'';"
                    + "out.breply=b?((b.querySelector('.thejawn_bubble_reply')||{}).textContent||''):'';"
                    + "var ps=document.querySelectorAll('.assistant_view');var p=ps.length?ps[ps.length-1]:null;"
                    + "out.puser='';out.pguide='';out.pguideidx=-1;"
                    + "if(p){var bs=p.querySelectorAll('.chat_bubble');"
                    + "for(var i=bs.length-1;i>=0;i--){var el=bs[i];var row=el.parentElement;"
                    + "var flex=row?(row.style.justifyContent||''):'';"
                    + "if(!out.puser&&flex==='flex-end'){out.puser=el.textContent||'';}"
                    + "else if(!out.pguide&&flex!=='flex-end'){out.pguide=el.textContent||'';out.pguideidx=i;}"
                    + "if(out.puser&&out.pguide){break;}}}"
                    + "return JSON.stringify(out);}catch(e){return '{}';}})()";
                try {
                    page.evaluateJavascript(js, value -> {
                        if (bubble == null) { return; }
                        applyMirrorSnapshot(decodeJsString(value));
                        ui.postDelayed(bubbleMirrorPoll, 600);
                    });
                } catch (Throwable t) {
                    ui.postDelayed(bubbleMirrorPoll, 900);
                }
            }
        };
        ui.postDelayed(bubbleMirrorPoll, 400);
    }

    private static void stopBubbleMirror() {
        if (bubbleMirrorPoll != null) {
            ui.removeCallbacks(bubbleMirrorPoll);
            bubbleMirrorPoll = null;
        }
    }

    private static void applyMirrorSnapshot(String json) {
        if (bubbleCaptureActive) { return; }
        JSONObject snap;
        try {
            snap = new JSONObject(json == null || json.isEmpty() ? "{}" : json);
        } catch (Throwable t) {
            return;
        }
        String byou = snap.optString("byou", "").trim();
        String breply = snap.optString("breply", "");
        String puser = snap.optString("puser", "").trim();
        String pguide = snap.optString("pguide", "");
        int pguideIdx = snap.optInt("pguideidx", -1);
        boolean pageReal = !breply.trim().isEmpty()
            && !breply.contains("Thinking") && !breply.contains("Still thinking");
        boolean pageNewReply = pageReal && !breply.equals(mirrorLastPageReply);
        boolean panelReal = !pguide.trim().isEmpty();
        // A new guide node (even with identical text) counts; a new user
        // line above the old guide node does not.
        boolean panelNewReply = panelReal
            && (!pguide.equals(mirrorLastPanelReply) || pguideIdx != mirrorLastPanelGuideIdx);
        boolean panelUserNew = !puser.isEmpty() && !puser.equals(mirrorLastPanelUser);
        mirrorLastPageReply = breply;
        mirrorLastPanelReply = pguide;
        mirrorLastPanelGuideIdx = pguideIdx;
        mirrorLastPanelUser = puser;
        if (pageNewReply) {
            applyMirrorPair(byou, breply);
        }
        else if (panelNewReply
                && (!bubbleBusy || puser.equals(bubbleYouValue.trim()))) {
            // While a native turn owns the bubble, a late panel answer to
            // an older question must not paint over it.
            applyMirrorPair(puser.isEmpty() ? bubbleYouValue : puser, pguide);
        }
        else if (!bubbleBusy && panelUserNew && !puser.equals(bubbleYouValue.trim())) {
            // The panel heard the person; its answer has not landed yet.
            // Show thinking under the new line, never the previous answer.
            applyMirrorPair(puser, "Thinking\u2026");
        }
    }

    private static void applyMirrorPair(String you, String reply) {
        String said = you == null ? "" : you.trim();
        String answer = reply == null ? "" : reply.trim();
        if (said.equals(bubbleYouValue.trim()) && answer.equals(bubbleReplyValue.trim())) {
            return;
        }
        if (!said.isEmpty() && !said.equals(bubbleYouValue.trim())
                && !bubbleYouValue.trim().isEmpty()) {
            bubbleYouPrevValue = bubbleYouValue;
            bubbleReplyPrevValue = bubbleReplyValue;
        }
        if (!said.isEmpty()) { bubbleYouValue = said; }
        bubbleReplyValue = answer;
        bubbleChatOpen = true;
        bubbleExchangeAt = System.currentTimeMillis();
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        paintBubble();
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
     *  the browser actions. Runs on its own thread: the HTTP calls block for
     *  up to 30s, and on the UI thread that froze the IME and the Ask button
     *  solid. Callers must not invoke it on the main thread. */
    private static void askGuideNative(Context context, String said, String model,
                                       int generation) {
        String thread = "";
        try {
            JSONArray messages = new JSONArray();
            // The exchange before this one rides along, so a follow-up asked
            // on the fallback path still has its context.
            if (!bubbleYouPrevValue.trim().isEmpty()) {
                JSONObject prevYou = new JSONObject();
                prevYou.put("role", "user");
                prevYou.put("content", bubbleYouPrevValue);
                messages.put(prevYou);
                if (!bubbleReplyPrevValue.trim().isEmpty()
                        && !bubbleReplyPrevValue.startsWith("Thinking")) {
                    JSONObject prevReply = new JSONObject();
                    prevReply.put("role", "assistant");
                    prevReply.put("content", bubbleReplyPrevValue);
                    messages.put(prevReply);
                }
            }
            JSONObject line = new JSONObject();
            line.put("role", "user");
            line.put("content", said);
            messages.put(line);
            thread = messages.toString();
        } catch (Throwable ignored) { }
        String character = companionCharacter();
        String contextJson = character.isEmpty() ? "{}"
            : "{\"character\":" + JSONObject.quote(character) + "}";
        String body = "transcript=" + urlEncode(thread)
            + "&context=" + urlEncode(contextJson)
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
            if (generation != bubbleGuideGeneration || bubble == null) { return; }
            bubbleYouValue = asked;
            bubbleReplyValue = reply;
            bubbleChatOpen = true;
            bubbleExchangeAt = System.currentTimeMillis();
            bubbleUnsolicited = false;
            cancelBubbleIdle();
            bubbleBusy = false;
            stopGuidePoll();
            paintBubble();
            if (voiceConverse) {
                startNativeListening();
                return;
            }
            if (bubbleInput != null) { bubbleInput.requestFocus(); }
        });
    }

    /** Off-thread entry to the native fallback, safe to call from the UI
     *  thread (the page-null and evaluate-failure paths do). */
    private static void startAskGuideNative(Context context, String said, String model,
                                            int generation) {
        new Thread(() -> askGuideNative(context, said, model, generation),
            "jawn-companion-guide-native").start();
    }

    // ---- the listening view ------------------------------------------------

    /** The WebUI's listening view: a small top-right dot and a pulsing ring
     *  around the face, orange and faster while the person is speaking. */
    private static void showListeningRing(boolean on) {
        // The QS listen tile reads the mic state from a pref, not a field:
        // this is the one path every listening start and stop goes through.
        JawnWidgets.setListening(app, on);
        if (app == null || window == null) { return; }
        if (!on) { hideListeningRing(); return; }
        if (listeningRing != null) {
            listeningRing.setActive("active".equals(companionStatus));
            positionListeningRing();
            return;
        }
        int faceW = params == null ? dp(app, 56) : params.width;
        int faceH = params == null ? dp(app, 67) : params.height;
        int margin = dp(app, 10);
        ListeningView view = new ListeningView(app);
        view.setActive("active".equals(companionStatus));
        view.setHearing(listeningHearing);
        view.setUnderstood(listeningUnderstood);
        listeningParams = new WindowManager.LayoutParams(
            faceW + 2 * margin, faceH + 2 * margin,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        listeningParams.gravity = Gravity.TOP | Gravity.START;
        positionListeningRing();
        try {
            window.addView(view, listeningParams);
            listeningRing = view;
            positionListeningRing();
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no listening ring: " + t);
            listeningRing = null;
            listeningParams = null;
        }
    }

    private static void setListeningHearing(boolean on) {
        listeningHearing = on;
        if (listeningRing != null) { listeningRing.setHearing(on); }
    }

    private static void setListeningUnderstood(boolean on) {
        listeningUnderstood = on;
        if (listeningRing != null) { listeningRing.setUnderstood(on); }
    }

    private static void positionListeningRing() {
        if (listeningRing == null || listeningParams == null || params == null || app == null) { return; }
        int margin = dp(app, 10);
        listeningParams.width = params.width + 2 * margin;
        listeningParams.height = params.height + 2 * margin;
        listeningParams.x = params.x - margin;
        listeningParams.y = params.y - margin;
        try { window.updateViewLayout(listeningRing, listeningParams); } catch (Throwable ignored) { }
    }

    private static void hideListeningRing() {
        if (listeningRing != null && window != null) {
            try { window.removeView(listeningRing); } catch (Throwable ignored) { }
        }
        listeningRing = null;
        listeningParams = null;
        listeningHearing = false;
        listeningUnderstood = false;
    }

    // ---- the bubble and listening renderers --------------------------------

    private static final class BubbleFrame extends FrameLayout {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path cardPath = new Path();
        private final Path tailPath = new Path();
        private final RectF body = new RectF();
        private final float radius;
        private final float border;
        private final float tailLength;
        private final float tailHalf;
        private String side = "above";
        private float arrow = 0f;

        BubbleFrame(Context context) {
            super(context);
            radius = dp(context, 12);
            border = Math.max(1, dp(context, 2));
            tailLength = dp(context, 14);
            tailHalf = dp(context, 10);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(COL_PANEL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(border);
            strokePaint.setColor(COL_LINE);
            setWillNotDraw(false);
            setPadding(0, 0, 0, Math.round(tailLength));
        }

        @Override public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                resetBubbleIdle();
            }
            return super.dispatchTouchEvent(ev);
        }

        void setTail(String nextSide, float nextArrow) {
            if (nextSide == null) { nextSide = "above"; }
            boolean changed = !nextSide.equals(side) || Math.abs(nextArrow - arrow) > 0.5f;
            side = nextSide;
            arrow = nextArrow;
            int l = 0, t = 0, r = 0, b = 0;
            if ("right".equals(side)) { l = Math.round(tailLength); }
            else if ("left".equals(side)) { r = Math.round(tailLength); }
            else if ("above".equals(side)) { b = Math.round(tailLength); }
            else if ("below".equals(side)) { t = Math.round(tailLength); }
            if (getPaddingLeft() != l || getPaddingTop() != t
                    || getPaddingRight() != r || getPaddingBottom() != b) {
                setPadding(l, t, r, b);
            }
            if (changed) { invalidate(); }
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w > 0 && h > 0) {
                float left = getPaddingLeft();
                float top = getPaddingTop();
                float right = w - getPaddingRight();
                float bottom = h - getPaddingBottom();
                float inset = border / 2f;
                body.set(left + inset, top + inset, right - inset, bottom - inset);
                cardPath.reset();
                float r = Math.max(0f, radius - inset);
                cardPath.addRoundRect(body, r, r, Path.Direction.CW);
                tailPath.reset();
                int edge = dp(getContext(), 18);
                if (!"none".equals(side)) {
                    if ("right".equals(side)) {
                        float ay = Math.max(top + edge, Math.min(bottom - edge, top + arrow));
                        tailPath.moveTo(left - tailLength, ay);
                        tailPath.lineTo(left + border, ay - tailHalf);
                        tailPath.lineTo(left + border, ay + tailHalf);
                    }
                    else if ("left".equals(side)) {
                        float ay = Math.max(top + edge, Math.min(bottom - edge, top + arrow));
                        tailPath.moveTo(right + tailLength, ay);
                        tailPath.lineTo(right - border, ay - tailHalf);
                        tailPath.lineTo(right - border, ay + tailHalf);
                    }
                    else if ("above".equals(side)) {
                        float ax = Math.max(left + edge, Math.min(right - edge, left + arrow));
                        tailPath.moveTo(ax, bottom + tailLength);
                        tailPath.lineTo(ax - tailHalf, bottom - border);
                        tailPath.lineTo(ax + tailHalf, bottom - border);
                    }
                    else {
                        float ax = Math.max(left + edge, Math.min(right - edge, left + arrow));
                        tailPath.moveTo(ax, top - tailLength);
                        tailPath.lineTo(ax - tailHalf, top + border);
                        tailPath.lineTo(ax + tailHalf, top + border);
                    }
                    tailPath.close();
                    cardPath.op(tailPath, Path.Op.UNION);
                }
                canvas.drawPath(cardPath, fillPaint);
                canvas.drawPath(cardPath, strokePaint);
            }
            super.dispatchDraw(canvas);
        }
    }

    private static final class BubbleScrollView extends ScrollView {
        private int maxHeight;

        BubbleScrollView(Context context) {
            super(context);
            setFillViewport(false);
        }

        boolean setMaxHeight(int px) {
            int cap = Math.max(1, px);
            if (cap == maxHeight) { return false; }
            maxHeight = cap;
            return true;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int spec = maxHeight > 0
                ? View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
                : heightMeasureSpec;
            super.onMeasure(widthMeasureSpec, spec);
        }
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeight;

        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            this.maxHeight = Math.max(1, maxHeight);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int cap = View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, cap);
        }
    }

    private static final class ListeningView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final long started = SystemClock.uptimeMillis();
        private boolean hearing;
        private boolean understood;
        private boolean active = true;

        ListeningView(Context context) {
            super(context);
            setBackgroundColor(Color.TRANSPARENT);
        }

        void setHearing(boolean on) {
            if (hearing != on) {
                hearing = on;
                invalidate();
            }
        }

        void setUnderstood(boolean on) {
            if (understood != on) {
                understood = on;
                invalidate();
            }
        }

        void setActive(boolean on) {
            if (active != on) {
                active = on;
                invalidate();
            }
        }

        private static float keyFrame(float t, float start, float peak) {
            t = t - (float) Math.floor(t);
            if (t < 0.5f) {
                float u = t / 0.5f;
                float e = (1f - (float) Math.cos(Math.PI * u)) / 2f;
                return start + (peak - start) * e;
            }
            float u = (t - 0.5f) / 0.5f;
            float e = (1f - (float) Math.cos(Math.PI * u)) / 2f;
            return peak + (start - peak) * e;
        }

        private static int withAlpha(int color, float alpha) {
            int a = Math.max(0, Math.min(255, Math.round(255f * alpha)));
            return (color & 0x00FFFFFF) | (a << 24);
        }

        @Override protected void onDraw(Canvas canvas) {
            float elapsed = (SystemClock.uptimeMillis() - started) / 1000f;
            int w = getWidth();
            int h = getHeight();
            int margin = dp(getContext(), 10);
            float pw = w - 2 * margin;
            float ph = h - 2 * margin;
            if (pw <= 0 || ph <= 0) { return; }
            float cx = margin + pw / 2f;
            float cy = margin + ph / 2f;
            float rx = pw / 2f + dp(getContext(), 4);
            float ry = ph / 2f + dp(getContext(), 4);
            float dur = hearing ? 0.55f : 1.8f;
            float rAlpha = active ? keyFrame(elapsed / dur, 0.4f, 1.0f) : 1.0f;
            float rScale = active ? keyFrame(elapsed / dur, 0.98f, 1.04f) : 1.0f;
            int rColor = understood ? 0xFF35D461
                : (hearing ? 0xFFFF8C00 : 0xFFFFD400);
            oval.set(cx - rx, cy - ry, cx + rx, cy + ry);
            canvas.save();
            canvas.scale(rScale, rScale, cx, cy);
            paint.setStyle(Paint.Style.STROKE);
            int[] widths = hearing ? new int[] { 20, 12, 6 } : new int[] { 16, 10, 5 };
            float[] factors = hearing ? new float[] { 0.12f, 0.17f, 0.24f }
                : new float[] { 0.08f, 0.13f, 0.20f };
            for (int i = 0; i < widths.length; i++) {
                paint.setStrokeWidth(dp(getContext(), widths[i]));
                paint.setColor(withAlpha(rColor, rAlpha * factors[i]));
                canvas.drawOval(oval, paint);
            }
            paint.setStrokeWidth(dp(getContext(), 2));
            paint.setColor(withAlpha(rColor, rAlpha));
            canvas.drawOval(oval, paint);
            canvas.restore();

            float dAlpha = active ? keyFrame(elapsed / 1.8f, 0.65f, 1.0f) : 1.0f;
            float dScale = active ? keyFrame(elapsed / 1.8f, 0.9f, 1.1f) : 1.0f;
            int dColor = understood ? 0xFF35D461
                : (hearing ? 0xFFFF8C00 : 0xFFFFD400);
            float dcx = margin + pw - dp(getContext(), 4);
            float dcy = margin + dp(getContext(), 4);
            canvas.save();
            canvas.scale(dScale, dScale, dcx, dcy);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(dColor, 0.28f * dAlpha));
            canvas.drawCircle(dcx, dcy, dp(getContext(), 8), paint);
            paint.setColor(withAlpha(0xFF141414, dAlpha));
            canvas.drawCircle(dcx, dcy, dp(getContext(), 6), paint);
            paint.setColor(withAlpha(dColor, dAlpha));
            canvas.drawCircle(dcx, dcy, dp(getContext(), 5), paint);
            canvas.restore();
            if (active) { postInvalidateOnAnimation(); }
        }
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

    private static String phoneDeviceId() {
        String id = "";
        try {
            id = android.provider.Settings.Secure.getString(
                app.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable ignored) { }
        if (id == null) { id = ""; }
        id = id.replaceAll("[^A-Za-z0-9]", "");
        if (id.length() > 16) { id = id.substring(0, 16); }
        return "phone-" + (id.isEmpty() ? "android" : id);
    }

    /** Tell the house's arbiter this phone owns the microphone (or let it go). */
    private static void claimPhone(boolean claim) {
        claimPhone(claim, false, 0, 0, null);
    }

    private static void claimPhone(boolean claim, boolean explicit, int confidence,
                                   int snr, ClaimCallback done) {
        final Context context = app;
        if (context == null) {
            if (done != null) { done.done(true, ""); }
            return;
        }
        final String device = phoneDeviceId();
        String pref = "auto";
        try {
            pref = context.getSharedPreferences("jawn_wake_word", Context.MODE_PRIVATE)
                    .getString("preference", "auto");
        } catch (Throwable ignored) { }
        final String preference = (pref == null || pref.isEmpty()) ? "auto" : pref;
        new Thread(() -> {
            boolean granted = true;
            String holder = "";
            try {
                StringBuilder body = new StringBuilder();
                body.append("action=").append(claim ? "claim" : "release");
                body.append("&device=").append(urlEncode(device));
                body.append("&kind=phone");
                body.append("&explicit=").append(explicit ? "1" : "0");
                body.append("&ui_focused=1");
                body.append("&preference=").append(urlEncode(preference));
                if (claim) {
                    body.append("&onset_ms=").append(System.currentTimeMillis());
                    body.append("&confidence=").append(Math.max(0, Math.min(255, confidence)));
                    body.append("&snr=").append(Math.max(0, Math.min(50, snr)));
                    body.append("&transport=http");
                }
                String raw = managerPost(context, "/manager/sound/wake/claim", body.toString());
                if (claim && raw != null && !raw.isEmpty()) {
                    try {
                        JSONObject answer = new JSONObject(raw);
                        if ("yield".equals(answer.optString("decision"))) {
                            granted = false;
                            holder = answer.optString("holder");
                        }
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
            if (done != null) {
                final boolean ok = granted;
                final String who = holder;
                ui.post(() -> done.done(ok, who));
            }
        }, "jawn-claim").start();
    }

    /** The phone's listening claim follows the session: the first listen arms it. */
    private static void phoneListenStart() {
        if (app == null) { return; }
        phoneClaimGen++;
        phoneClaimed = true;
        claimPhone(true, true, 255, 0, null);
    }

    /** The room's lease is released when listening stops. */
    private static void phoneListenStop() {
        if (app == null) { return; }
        phoneClaimGen++;
        voiceFromWakeWord = false;
        if (phoneClaimed) {
            phoneClaimed = false;
            claimPhone(false);
        }
        JawnWakeService.resume(app);
    }

    /** A double tap: converse. The ring is the only listening indicator;
     *  no speech bubble opens. The mic reopens after each answer until
     *  the next double tap or "bye jawn". */
    private static void startListening() {
        hideContextMenu();
        clearBubbleCapture();
        clearBubbleContext();
        voiceConverse = true;
        voiceFromWakeWord = false;
        startNativeListening();
    }

    /** A wake word fired in JawnWakeService: show the face if needed and
     *  start the passive claim before the microphone opens. */
    public static void startFromWakeWord(final Context context, final int confidence,
                                         final int snr) {
        if (context == null) { return; }
        final Context application = context.getApplicationContext();
        ui.post(() -> {
            phoneWakeConfidence = Math.max(0, Math.min(255, confidence));
            phoneWakeSnr = Math.max(0, Math.min(50, snr));
            voiceFromWakeWord = true;
            if (app == null) {
                show(application);
            }
            ui.post(() -> {
                if (app == null) {
                    voiceFromWakeWord = false;
                    JawnWakeService.resume(application);
                    return;
                }
                startListeningFromWake();
            });
        });
    }

    private static void startListeningFromWake() {
        hideContextMenu();
        clearBubbleCapture();
        clearBubbleContext();
        voiceConverse = true;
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
            voiceFromWakeWord = false;
            voiceRequested = false;
            voiceListening = false;
            updateMicLabel();
            voiceNotice("Allow the microphone to let Jawn listen. Open Android "
                + "settings, allow Microphone for JawnOS, then double-tap again.");
            return;
        }
        JawnWakeService.pause(app);
        if (voiceFromWakeWord) {
            final int gen = ++phoneClaimGen;
            voiceRequested = false;
            voiceListening = false;
            phoneClaimed = true;
            claimPhone(true, false, phoneWakeConfidence, phoneWakeSnr, (granted, holder) -> {
                if (gen != phoneClaimGen) { return; }
                if (!granted) {
                    phoneClaimed = false;
                    voiceFromWakeWord = false;
                    voiceConverse = false;
                    voiceRequested = false;
                    voiceListening = false;
                    hideListeningRing();
                    updateMicLabel();
                    JawnLog.append("wake word yielded to "
                        + (holder == null ? "" : holder));
                    if (app != null) { JawnWakeService.resume(app); }
                    return;
                }
                voiceFromWakeWord = false;
                beginNativeListening();
            });
            return;
        }
        phoneListenStart();
        beginNativeListening();
    }

    private static void beginNativeListening() {
        if (app == null) { return; }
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
        // The ring comes up with the ask, not only when the recogniser
        // answers: while a one-shot or converse listen is in flight the
        // person must see he is being heard. Error/stop paths hide it.
        showListeningRing(true);
        setListeningHearing(false);
        setListeningUnderstood(false);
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
        showListeningRing(true);
        setListeningHearing(false);
        setListeningUnderstood(false);
        updateMicLabel();
        WebView page = web;
        if (page == null || recorder == null) {
            voiceRequested = false;
            phoneListenStop();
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
                phoneListenStop();
                voiceNotice(voiceFailure(why));
            }
        };
        ui.postDelayed(voiceFallbackTimeout, 1800);
    }

    /** A second double tap stops at once; the bubble cross never stops it. */
    private static void stopNativeListening() {
        voiceConverse = false;
        voiceStopping = true;
        phoneListenStop();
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
        if ("hearing".equals(state)) {
            cancelVoiceFallbackTimeout();
            voiceStopping = false;
            voiceFallback = false;
            voiceRequested = true;
            voiceListening = true;
            updateMicLabel();
            showListeningRing(true);
            setListeningHearing(true);
            setListeningUnderstood(false);
            return;
        }
        if ("listening".equals(state)) {
            cancelVoiceFallbackTimeout();
            voiceStopping = false;
            voiceFallback = false;
            voiceRequested = true;
            voiceListening = true;
            updateMicLabel();
            showListeningRing(true);
            setListeningHearing(false);
            setListeningUnderstood(false);
            return;
        }
        if ("stopped".equals(state)) {
            // While the recorder fallback owns the microphone, the recogniser's
            // stop is not the end of the listening turn.
            if (voiceFallback) { return; }
            voiceRequested = false;
            voiceListening = false;
            if (!voiceConverse) { phoneListenStop(); }
            if (!listeningUnderstood) { hideListeningRing(); }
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
            phoneListenStop();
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
        // voiceConverse deliberately survives: finishGuide reopens the mic
        // when this turn settles, unless the phrase itself ends it.
        String said = text == null ? "" : text.trim();
        if (said.isEmpty()) {
            hideListeningRing();
            updateMicLabel();
            if (voiceConverse) { startNativeListening(); }
            else { phoneListenStop(); }
            return;
        }
        if (voiceConverse && said.matches("(?i)^(?:bye|goodbye|good ?night|"
                + "that's all|that is all|we're done)[,!\\. ]+jawn\\b.*")) {
            voiceConverse = false;
            phoneListenStop();
            hideListeningRing();
            updateMicLabel();
            voiceNotice("Alright \u2014 I'll be here.");
            return;
        }
        // He understood the phrase: keep the ring on in green until the answer
        // settles (finishGuide hides it, or reopens the mic for the next turn).
        setListeningHearing(false);
        setListeningUnderstood(true);
        updateMicLabel();
        if (!voiceConverse) { phoneListenStop(); }
        if (bubble == null) { showBubble(); }
        if (bubble == null || bubbleInput == null) {
            hideListeningRing();
            return;
        }
        bubbleInput.setText(said);
        sendBubble();
    }

    private static void voiceNotice(String message) {
        if (app == null) { return; }
        if (bubble == null) { showBubble(); }
        if (bubble == null) { return; }
        clearBubbleCapture();
        clearBubbleContext();
        bubbleTextValue = message == null ? "" : message;
        bubbleChatOpen = false;
        bubbleShownId = "";
        bubbleVerdictId = "";
        bubbleUnsolicited = false;
        cancelBubbleIdle();
        paintBubble();
    }

    private static void updateMicLabel() {
        boolean hearing = voiceRequested || voiceListening || voiceFallback;
        if (bubbleClose != null) {
            bubbleClose.setContentDescription("Dismiss");
        }
        if (bubbleAsk != null) {
            bubbleAsk.setContentDescription(hearing
                ? "Stop listening"
                : "Ask by voice, or send what is typed");
        }
    }

    /** Always raise the soft IME for the bubble entry (SHOW_FORCED, not the
     *  implicit hint an overlay window often loses). */
    private static void showKeyboard(View view) {
        if (view == null) { return; }
        try {
            InputMethodManager imm = (InputMethodManager)
                app.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) { imm.showSoftInput(view, InputMethodManager.SHOW_FORCED); }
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

    /** The soft keyboard's height in px, 0 when it is not up. Fallback for
     *  the bubble's own IME insets, which drive placeBubble live. */
    private static int imeHeightPx(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 30) { return 0; }
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            android.view.WindowInsets insets = wm.getCurrentWindowMetrics().getWindowInsets();
            if (insets == null || !insets.isVisible(android.view.WindowInsets.Type.ime())) { return 0; }
            return insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
        } catch (Throwable ignored) {
            return 0;
        }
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
        /* Opening the menu is not a tap on him: a tap still waiting out its
           double-tap beat must not pop the bubble under the menu. */
        if (tapPending != null) {
            ui.removeCallbacks(tapPending);
            tapPending = null;
        }
        lastTapAt = 0;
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
        contextMenuSurface = spec.optString("surface", "desktop");
        if (!"webui".equals(contextMenuSurface) && !"adaptive".equals(contextMenuSurface)) {
            contextMenuSurface = "desktop";
        }
        contextMenuStatus = "active";
        String menuCharacter = spec.optString("character", "jawn");
        contextMenuCharacter = menuCharacter.isEmpty() || "null".equals(menuCharacter)
            ? "jawn" : menuCharacter;
        try {
            JSONObject state = new JSONObject(stateRaw == null ? "{}" : stateRaw);
            contextMenuStatus = state.optString("status", "active");
            setCompanionStatus(contextMenuStatus);
            cacheGreetings(state);
            String size = state.optString("size", "");
            if (size.equals("small") || size.equals("medium") || size.equals("large")
                    || size.equals("xl") || size.equals("gigantic") || size.equals("humungous")) {
                contextMenuSize = size;
            }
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
        // The Character submenu lists the whole cast, so cap the sheet and
        // scroll it instead of letting it run past the glass.
        MaxHeightScrollView scroller = new MaxHeightScrollView(app,
            Math.max(dp(app, 160), Math.round(screen[1] * 0.7f)));
        scroller.addView(root, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        scroller.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                hideContextMenu();
            }
            return false;
        });
        try {
            window.addView(scroller, contextMenuParams);
            contextMenu = scroller;
            scroller.post(() -> {
                if (contextMenu == null || app == null) { return; }
                int h = scroller.getHeight();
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
        if (id.startsWith("size:")) { return id.substring(5).equals(contextMenuSize); }
        if (id.startsWith("character:")) { return id.substring(10).equals(contextMenuCharacter); }
        if ("position:pin".equals(id)) { return System.currentTimeMillis() < manualUntil; }
        if ("surface:webui".equals(id)) { return "webui".equals(contextMenuSurface); }
        if ("surface:desktop".equals(id)) { return "desktop".equals(contextMenuSurface); }
        if ("surface:adaptive".equals(id)) { return "adaptive".equals(contextMenuSurface); }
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
        if (id.startsWith("size:")) {
            final String next = id.substring(5);
            contextMenuSize = next;
            /* Immediate: resize the window now at the phone's size for the
               name (the reading's mobile table), clamped like ready(). */
            int[] dims = null;
            if (next.equals("small")) { dims = new int[] {44, 53}; }
            else if (next.equals("large")) { dims = new int[] {72, 86}; }
            else if (next.equals("xl")) { dims = new int[] {96, 115}; }
            else if (next.equals("gigantic")) { dims = new int[] {128, 154}; }
            else if (next.equals("humungous")) { dims = new int[] {160, 192}; }
            else { dims = new int[] {56, 67}; }
            if (params != null && context != null) {
                params.width = Math.max(1, dp(context, dims[0]));
                params.height = Math.max(1, dp(context, dims[1]));
                clamp(params, context);
                update();
            }
            /* Then persist, and reload only once the post has landed: a
               timed reload raced the post and re-read the old size. */
            new Thread(() -> {
                managerPost(context, "/manager/setting_setter",
                    "app=health&setting=thejawn_companion_size&value=" + urlEncode(next));
                if (web != null) {
                    ui.post(() -> { if (web != null) web.reload(); });
                }
            }).start();
            return;
        }
        if (id.startsWith("character:")) {
            final String next = id.substring(10);
            contextMenuCharacter = next;
            /* The same house-wide op the Intelligence Guide pill writes;
               the overlay reload draws this slot's character for Shuffle. */
            new Thread(() -> {
                managerPost(context, "/manager/intelligence/guide",
                    "op=guide_character&value=" + urlEncode(next));
                if (web != null) {
                    ui.post(() -> { if (web != null) web.reload(); });
                }
            }).start();
            return;
        }
        if ("position:pin".equals(id)) {
            long pinNow = System.currentTimeMillis();
            manualUntil = pinNow + MANUAL_HOLD_MS;
            manualAt = pinNow;
            if (context != null && params != null) {
                manualX = params.x;
                manualY = params.y;
                prefs(context).edit()
                    .putLong("manual_until", manualUntil)
                    .putLong("manual_at", manualAt)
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
        if ("chat:open".equals(id)) {
            togglePanel();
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
            surface = "webui";
            contextMenuSurface = "webui";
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
            surface = "desktop";
            contextMenuSurface = "desktop";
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
                startBubblePoll();
            }
            return;
        }
        if ("surface:adaptive".equals(id)) {
            surface = "adaptive";
            contextMenuSurface = "adaptive";
            new Thread(() -> managerPost(context, "/manager/sound/wake/surface", "surface=adaptive")).start();
            /* The page face owns the glass while the app is in front; the
               overlay comes back on the first blur or pause. */
            final WebView page = managerPage;
            boolean focused = page != null && page.hasWindowFocus();
            onManagerFocus(context, focused);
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

    /** Record the shared surface choice (the page's menu calls this through
     *  the JawnOverlay bridge; the native menu sets it directly). */
    public static void setSurface(String value) {
        surface = ("webui".equals(value) || "adaptive".equals(value)) ? value : "desktop";
        if (managerPage == null) { return; }
        if ("adaptive".equals(surface)) {
            onManagerFocus(managerPage.getContext(), managerPage.hasWindowFocus());
            return;
        }
        if ("desktop".equals(surface)) {
            /* The page's own menu can hand him back to this overlay even when
               the manager has no GTK widget (Android): the bridge is the
               authority for this window, not the server's widget reading.
               An adaptive hand-over only hid the view, so make it visible
               again rather than calling show(), which leaves an existing
               window as it is. */
            adopt(managerPage);
            if (web != null) {
                web.setVisibility(View.VISIBLE);
                web.setAlpha(1f);
                startBubblePoll();
            }
            else {
                show(app != null ? app : managerPage.getContext());
            }
            return;
        }
        hide(managerPage.getContext());
    }

    /** Adaptive's hand-over: the page draws while its window is focused, and
     *  this window takes the glass when it is not. */
    public static void onManagerFocus(final Context context, final boolean focused) {
        if (!"adaptive".equals(surface)) { return; }
        final WebView page = managerPage;
        if (page != null) {
            page.post(() -> page.evaluateJavascript(
                "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay("
                    + (focused ? "false" : "true") + ");", null));
        }
        final Context ctx = context != null ? context
            : (page != null ? page.getContext() : app);
        ui.post(() -> {
            if (focused) {
                stopBubblePoll();
                hideBubble();
                hideListeningRing();
                if (web != null) { web.setVisibility(View.GONE); }
                return;
            }
            if (web == null) {
                if (ctx != null) { show(ctx); }
                return;
            }
            web.setVisibility(View.VISIBLE);
            web.setAlpha(1f);
            startBubblePoll();
        });
    }

    // ---- the Guide conversation (a double tap) -----------------------------

    private static void tapFace() {
        /* A tap while his menu stands open only puts the menu away; it is
           not a tap on him and must not open the bubble. */
        if (contextMenu != null) {
            hideContextMenu();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastTapAt < 320) {
            lastTapAt = 0;
            if (tapPending != null) {
                ui.removeCallbacks(tapPending);
                tapPending = null;
            }
            /* The double tap leaves only the ring: any bubble is put away
               and the mic toggles without opening a new one. */
            hideBubble();
            if (voiceConverse || voiceRequested || voiceListening || voiceFallback) {
                stopNativeListening();
            }
            else { startListening(); }
            return;
        }
        lastTapAt = now;
        if (tapPending != null) { ui.removeCallbacks(tapPending); }
        tapPending = () -> {
            tapPending = null;
            if (bubble == null) { showBubbleForTap(); }
            else { hideBubble(); }
        };
        ui.postDelayed(tapPending, 320);
    }

    /** Public door for the default-assistant entry (JawnAssistantActivity):
     *  the same converse the face's double tap starts — the ring and mic —
     *  so an assistant gesture lands in the same place. Posted after show()
     *  so a cold process has app set before listening starts. */
    public static void converseFromAssistant() {
        ui.post(() -> {
            if (app == null) { return; }
            startListening();
        });
    }

    // ---- the floating Guide panel -----------------------------------------

    private static void togglePanel() {
        if (panel != null) { hidePanel(); return; }
        showPanel();
    }

    private static void showPanel() {
        if (app == null || window == null) { return; }
        if (panel != null) {
            if (panelInput != null) { panelInput.requestFocus(); }
            return;
        }
        final Context context = app;
        hideBubble();
        int[] usable = screen(context);
        int width = Math.min(dp(context, 390),
            Math.max(dp(context, 220), usable[0] - dp(context, 24)));
        int height = Math.min(dp(context, 540),
            Math.max(dp(context, 260), Math.round(display(context)[1] * 0.62f)));

        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(roundedBackground(COL_PANEL, 12f, COL_LINE, 1f));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(context, 12), dp(context, 8), dp(context, 8), dp(context, 8));
        TextView title = new TextView(context);
        title.setText(T("Guide"));
        title.setTextColor(COL_INK);
        title.setTextSize(15);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = bubbleIcon("\u00d7", T("Close the Guide panel"));
        close.setOnClickListener(v -> hidePanel());
        header.addView(close, new LinearLayout.LayoutParams(dp(context, 26), dp(context, 26)));
        outer.addView(header, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout chat = new LinearLayout(context);
        chat.setOrientation(LinearLayout.VERTICAL);
        chat.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        scroll.addView(chat, new FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        outer.addView(scroll, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView status = new TextView(context);
        status.setTextColor(COL_MUTED);
        status.setTextSize(12);
        status.setPadding(dp(context, 10), dp(context, 2), dp(context, 10), dp(context, 2));
        status.setVisibility(View.GONE);
        outer.addView(status, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout composer = new LinearLayout(context);
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 10));
        final EditText input = new EditText(context);
        input.setHint(T("Ask Jawn\u2026"));
        input.setTextColor(COL_INK);
        input.setHintTextColor(COL_MUTED);
        input.setTextSize(13);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setBackground(roundedBackground(COL_PANEL_2, 8f, COL_LINE, 1f));
        input.setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4));
        input.setOnEditorActionListener((v, actionId, event) -> {
            sendPanelQuestion();
            return true;
        });
        composer.addView(input, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView send = bubbleIcon(T("Send"), T("Send"));
        send.setOnClickListener(v -> sendPanelQuestion());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(context, 36));
        sendLp.leftMargin = dp(context, 6);
        composer.addView(send, sendLp);
        outer.addView(composer, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = Math.max(0, (usable[0] - width) / 2);
        lp.y = Math.max(topInset(context), (display(context)[1] - height) / 2);
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        try {
            window.addView(outer, lp);
            panel = outer;
            panelParams = lp;
            panelChat = chat;
            panelScroll = scroll;
            panelInput = input;
            panelStatus = status;
            panelTurns.clear();
            panelLoading = false;
            panelGeneration++;
            panelRenderTurns();
            panelInput.post(() -> {
                if (panelInput != input) { return; }
                input.requestFocus();
                showKeyboard(input);
            });
            loadPanelThread();
        } catch (Throwable t) {
            JawnLog.append("companion overlay: no panel: " + t);
            panel = null;
            panelParams = null;
            panelChat = null;
            panelScroll = null;
            panelInput = null;
            panelStatus = null;
        }
    }

    private static void hidePanel() {
        panelGeneration++;
        panelThreadGeneration++;
        panelLoading = false;
        if (panel != null) {
            hideKeyboard(panel);
            if (window != null) {
                try { window.removeView(panel); } catch (Throwable ignored) { }
            }
        }
        panel = null;
        panelParams = null;
        panelChat = null;
        panelScroll = null;
        panelInput = null;
        panelStatus = null;
    }

    private static void panelSetStatus(String text) {
        if (panelStatus == null) { return; }
        String value = text == null ? "" : text.trim();
        panelStatus.setText(value);
        panelStatus.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static TextView panelAddLine(String role, String content) {
        if (panelChat == null) { return null; }
        TextView line = bubbleLine("user".equals(role) ? COL_YOU : COL_THEM);
        line.setVisibility(View.VISIBLE);
        line.setText(content == null ? "" : content);
        line.setMaxWidth(Math.max(dp(app, 140), dp(app, 290)));
        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity("user".equals(role) ? Gravity.END : Gravity.START);
        row.addView(line, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        panelChat.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return line;
    }

    private static void panelScrollBottom() {
        if (panelScroll == null) { return; }
        panelScroll.post(() -> {
            if (panelScroll != null) { panelScroll.fullScroll(View.FOCUS_DOWN); }
        });
    }

    private static void panelRenderTurns() {
        if (panelChat == null) { return; }
        panelChat.removeAllViews();
        if (panelTurns.isEmpty()) {
            panelAddLine("assistant", T("Hi \u2014 ask me anything."));
        }
        else {
            for (String[] turn : panelTurns) {
                if (turn == null || turn.length < 2) { continue; }
                panelAddLine(turn[0], turn[1]);
            }
        }
        panelScrollBottom();
    }

    private static void loadPanelThread() {
        final Context context = app;
        if (context == null) { return; }
        final String character = companionCharacter();
        final int generation = ++panelThreadGeneration;
        new Thread(() -> {
            String raw = managerRequest(context, JawnThejawn.threadPath(20, character), null, 8000);
            JSONObject json = parseJsonObject(raw);
            if (json == null || !okJson(json)) { return; }
            JSONArray turns = json.optJSONArray("turns");
            if (turns == null) { return; }
            final List<String[]> clean = new ArrayList<>();
            for (int i = 0; i < turns.length(); i++) {
                JSONObject turn = turns.optJSONObject(i);
                if (turn == null) { continue; }
                String role = turn.optString("role", "");
                String content = turn.optString("content", "").trim();
                if (content.isEmpty()) { continue; }
                if (!"user".equals(role) && !"assistant".equals(role)) { continue; }
                if ("assistant".equals(role)
                        && (content.startsWith("{") || content.startsWith("["))) {
                    continue;
                }
                clean.add(new String[] { role, content });
            }
            ui.post(() -> {
                if (generation != panelThreadGeneration || panel == null || panelLoading) {
                    return;
                }
                panelTurns.clear();
                panelTurns.addAll(clean);
                panelRenderTurns();
            });
        }, "jawn-thejawn-panel-thread").start();
    }

    private static String panelActionSig(JSONObject action) {
        if (action == null) { return ""; }
        try {
            return canonicalJson(action).toString();
        } catch (Throwable ignored) {
            return action.optString("action", "");
        }
    }

    private static Object canonicalJson(Object value) throws Exception {
        if (value == null || value == JSONObject.NULL) { return JSONObject.NULL; }
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("expect".equals(k) || "thinking".equals(k) || "model".equals(k)
                        || "final".equals(k) || "raw".equals(k)) {
                    continue;
                }
                sorted.put(k, canonicalJson(object.opt(k)));
            }
            return new JSONObject(sorted);
        }
        if (value instanceof JSONArray) {
            JSONArray source = (JSONArray) value;
            JSONArray out = new JSONArray();
            for (int i = 0; i < source.length(); i++) {
                out.put(canonicalJson(source.opt(i)));
            }
            return out;
        }
        return value;
    }

    private static JSONObject panelPageAction(Context context, JSONObject action) {
        String device = "";
        try { device = JawnLauncher.getStoredDeviceUuid(context); } catch (Throwable ignored) { }
        String body = "action=" + urlEncode(action == null ? "{}" : action.toString());
        if (device != null && !device.trim().isEmpty()) {
            body += "&device_uuid=" + urlEncode(device.trim());
        }
        JSONObject sent = parseJsonObject(managerPost(context, "/manager/help/page_action", body));
        String id = sent == null ? "" : sent.optString("id", "");
        if (id.isEmpty()) { return null; }
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            String raw = managerRequest(context,
                "/manager/help/page_result?id=" + urlEncode(id), null, 5000);
            JSONObject data = parseJsonObject(raw);
            if (data != null && data.optBoolean("done", false)) {
                try {
                    JSONObject out = new JSONObject();
                    out.put("observation", data.optString("observation", ""));
                    out.put("friendly", data.optString("friendly", ""));
                    JSONObject result = data.optJSONObject("result");
                    out.put("result", result == null ? new JSONObject() : result);
                    return out;
                } catch (Throwable ignored) {
                    return null;
                }
            }
            try { Thread.sleep(250L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return null;
    }

    private static JSONObject panelVerbAction(Context context, JSONObject action, String turn) {
        String body = "action=" + urlEncode(action == null ? "{}" : action.toString())
            + "&turn=" + urlEncode(turn == null ? "" : turn)
            + "&app=" + urlEncode(action == null ? "" : action.optString("app", ""));
        JSONObject r = parseJsonObject(managerPost(context, "/manager/help/verb", body));
        try {
            JSONObject out = new JSONObject();
            if (r == null) {
                out.put("observation", T("The Guide could not run that action."));
                out.put("friendly", "");
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("outcome", "failed");
                out.put("result", res);
                return out;
            }
            String error = r.isNull("error") ? "" : r.optString("error", "");
            String obs = r.optString("observation", r.optString("speech", error)).trim();
            boolean ok = !(r.optInt("ok", 1) == 0 || !error.isEmpty()
                || obs.toLowerCase().startsWith("no such command")
                || "That action did not run.".equals(obs));
            String outcome = r.optString("outcome", ok ? "ran" : "failed");
            JSONObject res = new JSONObject();
            res.put("ok", ok);
            res.put("outcome", outcome);
            boolean verified = r.optBoolean("verified", false) || r.optInt("verified", 0) == 1;
            boolean staged = r.optBoolean("staged", false) || "staged".equals(outcome)
                || r.optBoolean("confirm", false) || r.optInt("confirm", 0) == 1;
            res.put("verified", verified);
            res.put("staged", staged);
            res.put("terminal", r.optBoolean("terminal", false) || r.optInt("terminal", 0) == 1);
            if (verified) { res.put("changed", true); }
            if (r.optBoolean("ephemeral", false) || r.optInt("ephemeral", 0) == 1) {
                res.put("ephemeral", true);
            }
            if (r.optBoolean("needs_fingerprint", false)
                    || r.optInt("needs_fingerprint", 0) == 1) {
                res.put("needs_fingerprint", true);
            }
            out.put("observation", obs.isEmpty() ? (ok ? "done" : "That action did not run.") : obs);
            out.put("friendly", "");
            out.put("result", res);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JSONObject panelRunAction(Context context, JSONObject action, String turn) {
        JSONObject bridged = panelPageAction(context, action);
        if (bridged != null) {
            JSONObject res = bridged.optJSONObject("result");
            if (res == null) {
                res = new JSONObject();
                try {
                    res.put("ok", !bridged.optString("observation", "").isEmpty()
                        || !bridged.optString("friendly", "").isEmpty());
                } catch (Throwable ignored) { }
            }
            try { bridged.put("result", res); } catch (Throwable ignored) { }
            return bridged;
        }
        return panelVerbAction(context, action, turn);
    }

    private static void sendPanelQuestion() {
        if (panel == null || panelInput == null) { return; }
        String said = panelInput.getText().toString().trim();
        if (said.isEmpty()) { return; }
        panelInput.setText("");
        final Context context = app;
        final int generation = ++panelGeneration;
        panelLoading = true;
        panelTurns.add(new String[] { "user", said });
        panelAddLine("user", said);
        final TextView pending = panelAddLine("assistant", T("Thinking\u2026"));
        panelSetStatus(T("Thinking\u2026"));
        panelScrollBottom();
        final JSONArray messages = new JSONArray();
        try {
            int start = Math.max(0, panelTurns.size() - 12);
            for (int i = start; i < panelTurns.size(); i++) {
                String[] turn = panelTurns.get(i);
                if (turn == null || turn.length < 2) { continue; }
                JSONObject line = new JSONObject();
                line.put("role", turn[0]);
                line.put("content", turn[1]);
                messages.put(line);
            }
        } catch (Throwable ignored) { }
        new Thread(() -> {
            String model = managerGuideModel(context);
            String character = companionCharacter();
            String contextJson = character.isEmpty() ? "{}"
                : "{\"character\":" + JSONObject.quote(character) + "}";
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            String lastOk = "";
            String obs = "";
            String reply = "";
            try {
                for (int step = 0; step < 6; step++) {
                    long since = System.currentTimeMillis();
                    String body = "question=" + urlEncode(said)
                        + "&transcript=" + urlEncode(messages.toString())
                        + "&context=" + urlEncode(contextJson)
                        + "&topic=&conversation=thejawn_bubble&model=" + urlEncode(model)
                        + "&source=companion&since=" + since;
                    JSONObject json = parseJsonObject(
                        managerPost(context, "/manager/help/act", body));
                    if (json == null) {
                        reply = T("I could not answer that just now.");
                        break;
                    }
                    String error = json.isNull("error") ? "" : json.optString("error", "");
                    if (!error.isEmpty()) { reply = error; break; }
                    JSONObject action = json.optJSONObject("action");
                    if (action == null) { action = new JSONObject(); }
                    String verb = action.optString("action", "");
                    if (verb.isEmpty() || "say".equals(verb) || "ask".equals(verb)
                            || "done".equals(verb)) {
                        reply = action.optString("text", json.optString("text", "")).trim();
                        if (reply.isEmpty()) { reply = T("I could not answer that just now."); }
                        break;
                    }
                    String sig = panelActionSig(action);
                    if (seen.contains(sig)) {
                        reply = !lastOk.isEmpty() ? lastOk
                            : (!obs.isEmpty() ? obs : T("I already tried that."));
                        break;
                    }
                    seen.add(sig);
                    JSONObject stepOut = panelRunAction(context, action,
                        json.optString("turn", ""));
                    obs = stepOut == null ? "" : stepOut.optString("observation", "").trim();
                    String friendly = stepOut == null ? "" : stepOut.optString("friendly", "").trim();
                    JSONObject result = stepOut == null ? null : stepOut.optJSONObject("result");
                    if (result == null) { result = new JSONObject(); }
                    try {
                        JSONObject actLine = new JSONObject();
                        actLine.put("role", "assistant");
                        actLine.put("content", action.toString());
                        messages.put(actLine);
                        JSONObject toolLine = new JSONObject();
                        toolLine.put("role", "tool");
                        toolLine.put("content", obs);
                        messages.put(toolLine);
                    } catch (Throwable ignored) { }
                    boolean ok = result.optBoolean("ok", false);
                    String outcome = result.optString("outcome", "");
                    boolean staged = result.optBoolean("staged", false) || "staged".equals(outcome);
                    boolean verified = result.optBoolean("verified", false);
                    boolean terminal = result.optBoolean("terminal", false);
                    boolean changed = !result.has("changed") || result.optBoolean("changed", true);
                    if (!friendly.isEmpty()) { reply = friendly; break; }
                    boolean finalIntent = json.optBoolean("final", false);
                    if (JawnCompanionBubble.panelStop(verb,
                            action.optJSONObject("expect") != null, ok, changed,
                            staged, verified, terminal, finalIntent)) {
                        reply = !obs.isEmpty() ? obs : (!friendly.isEmpty() ? friendly : T("Done."));
                        break;
                    }
                    if (ok && !"unverified".equals(outcome) && !obs.isEmpty()) {
                        lastOk = obs;
                    }
                    if (step == 5) {
                        reply = !lastOk.isEmpty() ? lastOk
                            : (!obs.isEmpty() ? obs
                                : T("I did not finish that in a few steps."));
                        break;
                    }
                }
            } catch (Throwable t) {
                reply = T("I could not answer that just now.");
            }
            if (reply == null || reply.isEmpty()) { reply = T("I could not answer that just now."); }
            final String answer = reply;
            ui.post(() -> {
                if (generation != panelGeneration || panel == null) { return; }
                panelLoading = false;
                if (pending != null) { pending.setText(answer); }
                else { panelAddLine("assistant", answer); }
                panelTurns.add(new String[] { "assistant", answer });
                panelSetStatus("");
                panelScrollBottom();
                if (panelInput != null) { panelInput.requestFocus(); }
            });
        }, "jawn-companion-panel-ask").start();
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
        return managerRequest(context, path, body, 30000);
    }

    private static String managerRequest(Context context, String path, String body,
                                         int timeoutMs) {
        if (context == null) { return null; }
        HttpURLConnection conn = null;
        try {
            int port = JawnLauncher.getJawnPort(context);
            String origin = "https://" + JawnLauncher.managerHost(context) + ":" + port;
            conn = (HttpURLConnection) new URL(origin + path).openConnection();
            JawnPhoneBridge.trustHouse(conn, context);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(Math.max(3000, timeoutMs));
            conn.setRequestProperty("Accept", "application/json");
            /* The manager admits a native cookie-authenticated POST that is
               marked as the app's own XHR; without this every overlay POST is
               refused as CSRF before the route runs. */
            JawnThejawn.markNativeRequest(conn);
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
