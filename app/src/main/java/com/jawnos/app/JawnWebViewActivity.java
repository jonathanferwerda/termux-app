package com.jawnos.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The JawnOS web app, full screen, in the app's own WebView.
 *
 * This is the home-screen "JawnOS UI" icon's target: unlike the installed PWA,
 * it does not depend on Chrome, a WebAPK, or the browser's trust of the house
 * certificate - so a certificate rotation cannot silently drop it. It loads the
 * saved ticket (JawnLauncher.getUiUrl) to sign in, falls back to the manager on
 * the configured domain, then loopback.
 *
 * NFC has no Web NFC in a WebView, so it is bridged natively (JawnNfcBridge,
 * exposed to the page as window.JawnNFC); the web app presents the same
 * NDEFReader surface over that bridge.
 */
public class JawnWebViewActivity extends Activity {

    private WebView web;
    private JawnNfcBridge nfc;
    private JawnCamera camera;
    private JawnContactsBridge contacts;
    private JawnSpeech speech;
    private JawnRecorder recorder;
    private JawnSensors sensors;
    private boolean sensorsWanted;
    private JawnAudioOboe audio;
    public static final String EXTRA_URL = "com.jawnos.app.EXTRA_URL";
    public static final String EXTRA_SHOW_WHEN_LOCKED = "com.jawnos.app.EXTRA_SHOW_WHEN_LOCKED";
    /** One-time proof that an in-app caller asked for this URL; see
     *  launchTrusted(). Never logged. */
    public static final String EXTRA_TRUSTED = "com.jawnos.app.EXTRA_TRUSTED";
    /** Tokens minted by launchTrusted(), removed when their intent arrives. A
     *  static set suffices because every caller that needs a trusted non-house
     *  launch runs in this process; an external app cannot read it. */
    private static final Set<String> trustedTokens = new LinkedHashSet<>();
    private static final int MAX_TRUSTED_TOKENS = 32;
    private boolean gateFallback = false;
    // The one peer host this activity instance may treat as the house, set only
    // from a URL that arrived with a valid launchTrusted() token. Any other
    // off-gate host stays untrusted (bridges detached, TLS cancelled).
    private String trustedExtraHost = "";
    // A device with no seeded JawnOS is provisioned once, in the background,
    // before the manager opens. A device that already has the house never
    // enters this path, so its launches are unchanged.
    private boolean firstRun = false;
    private boolean firstRunRunning = false;
    private String lastSplashStatus;
    // JawnNetwork is added in onCreate, but only the local JawnOS origin may
    // use it: onPageStarted removes it for any other page. onLocalPage is the
    // bridge's own guard (read from the WebView's JS thread).
    private JawnNetwork network;
    private boolean networkAttached = false;
    private volatile boolean onLocalPage = false;
    // Every native bridge is attached only while a house page is the main
    // frame; an off-house page gets none of them (see onPageStarted and
    // attachBridges/detachBridges). The map keeps each instance so it can
    // be re-attached when the view returns to the house.
    private final Map<String, Object> bridges = new LinkedHashMap<>();
    private boolean bridgesAttached = false;
    // one-time move of the paired device id into loopback
    private boolean migrateThenLoopback = false;
    // The page says when a track is playing, so the activity can leave the
    // WebView (and the music) running while it is in the background.
    private volatile boolean mediaPlaying = false;
    private boolean isResumed = false;
    private PermissionRequest pendingPermission;
    private ValueCallback<Uri[]> pendingFile;
    private GeolocationPermissions.Callback pendingGeo;
    private String pendingGeoOrigin;
    private static final int REQ_PERMS = 7001;
    private static final int REQ_FILE = 7002;
    private static final int REQ_GEO = 7003;
    private static final int REQ_LOC = 7004;
    private boolean pendingLocationStart = false;
    // Native update poll: ask the page every 30s to check /manager/health
    // for a new build (see pokeManagerHealthCheck). The Handler is not
    // paused by onPause the way the WebView's timers are, and onResume pokes
    // once more, so a build that landed while the app was away raises the
    // page's press-to-update pill without reopening the app.
    private final Handler updatePollHandler = new Handler(Looper.getMainLooper());
    private final Runnable updatePoll = new Runnable() {
        @Override public void run() {
            pokeManagerHealthCheck();
            updatePollHandler.postDelayed(this, 30000);
        }
    };

    /** Run the page's health check, if the manager bundle is loaded. */
    private void pokeManagerHealthCheck() {
        if (web == null) return;
        try {
            web.evaluateJavascript(
                "(function(){try{if(window.jawnosNativeHealthCheck)window.jawnosNativeHealthCheck();}catch(e){}})();",
                null);
        } catch (Throwable ignored) {
        }
    }
    // A launch bumps this; only the newest waiter may load its URL. A superseded
    // wait must not replace a page the person has since opened.
    private volatile int loadGeneration = 0;

    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // The dashboard's engine choice: a bare launch of this activity (the
        // home-screen icon, the JawnOS UI button) hands over to the own
        // jawn-web engine when the person chose it. A launch carrying a
        // destination URL or a trusted token stays here - the native host
        // loads the Manager root and would drop both - and so does a launch
        // before the house is installed, which provisions in this view.
        // See JawnWebEnginePref.shouldForwardToNative.
        Intent launch = getIntent();
        boolean barrier = launch != null && (launch.hasExtra(EXTRA_TRUSTED)
            || launch.hasExtra(EXTRA_SHOW_WHEN_LOCKED));
        if (JawnWebEnginePref.shouldForwardToNative(JawnLauncher.getWebEngine(this),
                launch != null && launch.hasExtra(EXTRA_URL), barrier,
                JawnLauncher.isJawnInstalled(this))) {
            JawnLog.append("web engine: forwarding the JawnOS UI launch to jawn-web");
            startActivity(new Intent(this, JawnNativeWebActivity.class));
            finish();
            return;
        }
        // Android 15+ forces edge-to-edge. Opt in everywhere and pad the
        // WebView by the bars it would otherwise sit under (the insets
        // listener below), so the page's own taskbar and bottom row are not
        // hidden by the status/navigation bar or the cutout. While
        // immersive() has the bars hidden the system-bar insets are zero,
        // so full screen still fills the display. (decorFits=true was
        // tried for keyboard insets: it broke the bars toggle and never
        // delivered IME insets on-device either — the overlay reads the
        // keyboard from the IMM instead.)
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        showWhenLockedIfAsked(getIntent());
        // Deliberately no FLAG_KEEP_SCREEN_ON: this is a UI, not a kiosk.
        // Holding the screen awake while it idles was the phone's biggest heat
        // and battery cost; the system screen timeout now applies normally.
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Location comes from the app's own GPS service, never from
        // navigator.geolocation: a WebView geolocation answer carries no
        // provider, so it cannot be told apart from a Wi-Fi guess.
        s.setGeolocationEnabled(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);

        web.setBackgroundColor(Color.BLACK);
        web.setWebViewClient(new HouseClient());
        web.setWebChromeClient(new HouseChrome());
        nfc = new JawnNfcBridge(this, this::runJs);
        camera = new JawnCamera(this, this::runJs);
        contacts = new JawnContactsBridge(this, this::runJs);
        speech = new JawnSpeech(this, this::runJs);
        recorder = new JawnRecorder(this, this::runJs);
        sensors = new JawnSensors(this);
        audio = new JawnAudioOboe(this, this::ensureAudioPermission);
        network = new JawnNetwork(this);
        // Register every bridge without attaching it yet: attachBridges below
        // is the only place that binds them to the WebView, so onPageStarted
        // can detach the whole set for an off-house document and re-attach it
        // when the house loads.
        bridges.put("JawnNFC", nfc);
        bridges.put("JawnCamera", camera);
        bridges.put("JawnContacts", contacts);
        bridges.put("JawnSms", new JawnSms(this, this::runJs));
        bridges.put("JawnScan", new JawnScan(this, this::runJs));
        // the music player keeps the WebView alive while a track plays
        bridges.put("JawnMedia", new JawnMedia());
        bridges.put("JawnPhone", new JawnPhoneBridge(this));
        bridges.put("JawnAdmin", new AdminBridge());
        // A remote workspace opens another full-screen manager, not the browser.
        bridges.put("JawnRemote", new JawnRemoteBridge(this));
        // the remote_control panel's VPN button: the embedded tailnet client owns
        // the exit node, so the page reads and sets it through this bridge
        bridges.put("JawnVPN", new JawnVpnBridge(this));
        bridges.put("JawnBiometric", new JawnBiometric(this, this::runJs));
        bridges.put("JawnBiometricKey", new JawnBiometricKey(this, this::runJs));
        // the on-screen keyboard's microphone: a WebView has no Web Speech API,
        // so dictation runs on the phone's own recognizer
        bridges.put("JawnSpeech", speech);
        // The manager page's layout report goes straight to the floating
        // window in this same process; the overlay does not poll for it.
        bridges.put("JawnOverlay", new CompanionLayoutBridge());
        // The eye-tracking calibration needs the real display and the WebView
        // rect in physical pixels, not just the page viewport between the bars.
        bridges.put("JawnDisplay", new DisplayBridge());
        bridges.put("JawnRecorder", recorder);
        // the paired-device id survives an origin change (the view moving to
        // 127.0.0.1) because universal.js mirrors it here
        bridges.put("JawnAppStorage", new JawnAppStorage(this));
        // the manager's only source of place: a GPS-provider foreground service
        bridges.put("JawnLocation", new JawnLocationBridge(this));
        // the phone's own compass: the Travel rose reads it at 50 Hz, with no
        // manager socket between the sensor and the page
        bridges.put("JawnSensors", sensors);
        bridges.put("JawnBrowse", new JawnBrowseBridge(this));
        // Studio's native audio path: a WebView's getUserMedia cannot ask for
        // an exclusive stream or read back the granted buffer, so the page
        // reads those facts from this bridge instead.
        bridges.put("JawnAudioOboe", audio);
        // The Rust take's page control: the engine's own start/stop and the
        // service that keeps the process alive (see JawnAudioEngineBridge).
        bridges.put("JawnAudioEngine", new JawnAudioEngineBridge(this));
        // the Network app: Wi-Fi/SSID/signal, interfaces, VPN and the connect
        // path. Only the local manager page may use it (see onPageStarted).
        bridges.put("JawnNetwork", network);
        attachBridges();
        // a service the person already turned on resumes with the view
        JawnLocationService.ensureStarted(this);
        // Opening the app is also a chance to re-arm the next clock alarm.
        JawnClockAlarm.sync(this);
        // a nudge for the page when something happens with no page's finger in
        // it - a call that just ended is filed from the service's own record
        JawnPhoneState.poster = this::runJs;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            // The floating face lives in its own overlay window, which gets
            // no IME insets: tell it the keyboard height so it steps clear.
            try {
                boolean vis = insets.isVisible(WindowInsetsCompat.Type.ime());
                int raw = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
                JawnCompanionOverlay.onManagerIme(vis ? raw : 0);
            } catch (Throwable ignored) { }
            return insets;
        });
        // The IME animation callback fires even when the apply-insets
        // listener goes quiet under the WebView; during an IME animation
        // the keyboard is by definition appearing/disappearing, so the
        // ignoring-visibility height is the live one.
        // Also listen on the decor view itself: under the WebView the
        // content-root listener can go quiet, the decor always dispatches.
        try {
            View decor = getWindow().getDecorView();
            ViewCompat.setOnApplyWindowInsetsListener(decor, (v, insets) -> {
                try {
                    boolean vis = insets.isVisible(WindowInsetsCompat.Type.ime());
                    int raw = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
                    int ign = -1;
                    try {
                        ign = insets.getInsetsIgnoringVisibility(
                            WindowInsetsCompat.Type.ime()).bottom;
                    } catch (Throwable ignored) { }
                    JawnCompanionOverlay.onManagerIme(vis ? raw : 0);
                } catch (Throwable ignored) { }
                return insets;
            });
        } catch (Throwable ignored) { }

        // The manager UI is static while it idles; a 120 Hz panel redrawing
        // it 120 times a second is battery and heat for no visible gain.
        // Pin this window to 60 Hz - the page still animates smoothly.
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.preferredRefreshRate = 60f;
        getWindow().setAttributes(lp);

        // An EXTRA_URL may arrive from another app through the exported launcher
        // alias, so it is accepted only when it is an http(s) URL on a host the
        // house answers on - or when it carries the one-time token an in-app
        // caller minted with launchTrusted() for a deliberate non-house launch
        // (a peer's Manager). Anything else is ignored and the destination (or
        // first-run setup) opens instead.
        String extraUrl = trustedExtraUrl(getIntent());
        if (extraUrl != null) {
            web.loadUrl(extraUrl);
            return;
        }
        if (JawnLauncher.isJawnInstalled(this)) {
            openDestination();
        } else {
            beginFirstRun();
        }
    }

    /** The everyday launch: the manager when the view holds a session, else
     *  the saved ticket (or the manager) on the house's host. */
    private void openDestination() {
        // The setup splash is about to be replaced; a later gate fallback
        // should not show the last setup line again.
        lastSplashStatus = null;
        String url = destination();
        loadWhenReady(url);
    }

    /** True while the WebView's top-level page is the local JawnOS origin. */
    boolean isLocalJawnPage() {
        return onLocalPage;
    }

    /** Keep the JawnNetwork interface on the local origin only. The activity
     *  may load the one allowed sponsor link in the WebView; that page (and
     *  anything else that is not the house) must not keep the bridge. */
    private void updateNetworkAccess(WebView view, String url) {
        String host;
        try {
            host = url == null ? "" : new URI(url).getHost();
        } catch (Exception e) {
            host = "";
        }
        if (host == null) host = "";
        boolean local = isLocalHost(host);
        onLocalPage = local;
        if (local == networkAttached) return;
        if (local) view.addJavascriptInterface(network, "JawnNetwork");
        else view.removeJavascriptInterface("JawnNetwork");
        networkAttached = local;
    }

    private boolean isLocalHost(String host) {
        if (host == null || host.isEmpty()) return false;
        if (host.equals("127.0.0.1") || host.equals("localhost")
                || host.equals("::1") || host.equals("[::1]")) return true;
        String domain = JawnLauncher.getJawnDomain(this);
        return !domain.isEmpty() && host.equalsIgnoreCase(domain);
    }

    /** Attach every page bridge. Called for a house (or the app's own splash)
     *  page and again whenever the view returns to the house. */
    private void attachBridges() {
        if (web == null || bridgesAttached) return;
        for (Map.Entry<String, Object> bridge : bridges.entrySet()) {
            web.addJavascriptInterface(bridge.getValue(), bridge.getKey());
        }
        bridgesAttached = true;
        networkAttached = true;
    }

    /** Remove every page bridge. The next loaded document sees none of them,
     *  so an off-house page (or a hostile URL) cannot reach SMS, contacts,
     *  camera, location, admin, VPN or the rest. */
    private void detachBridges() {
        if (web == null || !bridgesAttached) return;
        for (String name : bridges.keySet()) {
            web.removeJavascriptInterface(name);
        }
        bridgesAttached = false;
        networkAttached = false;
        onLocalPage = false;
    }

    /** True for a house main frame (which needs every bridge) or the app's own
     *  bundled splash (which needs JawnAdmin). */
    private boolean isHousePage(String url) {
        if (url == null) return false;
        if (url.startsWith("file:///android_asset/")) return true;
        return isTrustedHost(url);
    }

    /** True for a host this activity trusts: the local gate (the house domain,
     *  the manager host, loopback) or the one peer host that arrived with a
     *  valid launchTrusted() token for this instance. http(s) only. */
    private boolean isTrustedHost(String url) {
        String host = JawnWebUrl.hostOf(url);
        if (host.isEmpty()) return false;
        if (!trustedExtraHost.isEmpty() && host.equalsIgnoreCase(trustedExtraHost)) return true;
        return JawnWebGuard.allowed(this, url);
    }

    /** Load {@code url} on behalf of an in-app caller that deliberately targets
     *  a host the house gate would reject (a peer's Manager). The intent carries
     *  a random one-time token this activity accepts and removes; an external
     *  app cannot guess it, and it is never logged. */
    public static void launchTrusted(Context context, String url) {
        if (context == null) return;
        String target = url == null ? "" : url.trim();
        if (target.isEmpty()) return;
        String token = UUID.randomUUID().toString();
        synchronized (trustedTokens) {
            trustedTokens.add(token);
            // A launch that never arrives (the activity could not start) must
            // not grow the set: drop the oldest tokens first.
            while (trustedTokens.size() > MAX_TRUSTED_TOKENS) {
                java.util.Iterator<String> oldest = trustedTokens.iterator();
                oldest.next();
                oldest.remove();
            }
        }
        Intent intent = new Intent(context, JawnWebViewActivity.class);
        intent.putExtra(EXTRA_URL, target);
        intent.putExtra(EXTRA_TRUSTED, token);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            context.startActivity(intent);
        } catch (Throwable ignored) {
            synchronized (trustedTokens) {
                trustedTokens.remove(token);
            }
        }
    }

    /** Remove and return true when {@code token} came from launchTrusted(), so
     *  a token authorizes exactly one navigation. */
    private static boolean consumeTrusted(String token) {
        if (token == null || token.isEmpty()) return false;
        synchronized (trustedTokens) {
            return trustedTokens.remove(token);
        }
    }

    /** The URL to load from this intent, or null. A house host stands on its
     *  own; any other host needs the one-time token and a real http(s) URL, so
     *  a token can never carry javascript:/file:/data:. */
    private String trustedExtraUrl(Intent intent) {
        if (intent == null) return null;
        String url = intent.getStringExtra(EXTRA_URL);
        if (url == null || url.isEmpty()) return null;
        if (consumeTrusted(intent.getStringExtra(EXTRA_TRUSTED))) {
            String host = JawnWebUrl.hostOf(url);
            if (host.isEmpty()) return null;
            // The token names exactly one peer host to trust for this activity
            // instance (a remote workspace); a later token replaces it.
            trustedExtraHost = host;
            return url;
        }
        return JawnWebGuard.allowed(this, url) ? url : null;
    }

    /** First launch on a device with no house: show the splash and provision
     *  in the background ({@link JawnFirstRun}), then open the manager.
     *  Try again and a re-tap of the icon re-enter here; a running attempt is
     *  left alone. A device that is already installed never comes here. */
    private void beginFirstRun() {
        firstRun = true;
        if (firstRunRunning) {
            splashStatus(lastSplashStatus);
            return;
        }
        // Set the line before the splash starts loading: the page may finish
        // after this call, and onPageFinished replays the saved status.
        splashStatus("Setting up JawnOS for the first time...");
        showSplash();
        firstRunRunning = true;
        JawnFirstRun.start(this, new JawnFirstRun.Listener() {
            public void progress(String message) {
                splashStatus(message);
            }

            public void done(boolean ok, String message) {
                firstRunRunning = false;
                if (!ok) {
                    splashStatus(message == null ? "Setup failed. Tap Try again." : message);
                    return;
                }
                firstRun = false;
                if (message != null && !message.isEmpty()) {
                    android.widget.Toast.makeText(JawnWebViewActivity.this, message,
                            android.widget.Toast.LENGTH_LONG).show();
                }
                openDestination();
            }
        });
    }

    /** Straight to the manager when the view already holds a session - the
     *  splash (and its animation) is skipped and the view is kept; the ticket
     *  only when it does not, which is where the animation runs. */
    private String destination() {
        int port = JawnLauncher.getJawnPort(this);
        if (JawnLauncher.getJawnLoopback(this) && JawnLauncher.getStoredDeviceUuid(this).isEmpty()
                && JawnLauncher.getJawnDomain(this).length() > 0
                && JawnLauncher.portOpen(JawnLauncher.getJawnDomain(this), port, 900)) {
            // Loopback has no localStorage from the domain origin. Open the
            // domain form once so onPageFinished can copy the paired-device id
            // into JawnAppStorage, then move to loopback for good.
            //
            // Only when the domain actually answers. The house names resolve
            // through the tailnet, so on plain wifi this host is unknown; an
            // unconditional trip there after a reinstall (which clears the
            // device id) left the view on the splash until the person turned
            // the VPN on. With the domain silent, a fresh install goes straight
            // to loopback, which is where the id is minted anyway.
            migrateThenLoopback = true;
            return JawnLauncher.getDomainUiUrl(this, port);
        }
        String manager = JawnLauncher.getManagerUrl(this, port);
        copySessionToLoopback(manager);
        if (hasSession(manager)) return manager;
        return JawnLauncher.getUiUrl(this, port);
    }

    /** The session cookie is scoped to the origin. When the view opens at
     *  loopback, copy the domain's cookie there so an existing session survives
     *  the move; the ticket also mints a fresh one. */
    private void copySessionToLoopback(String url) {
        try {
            if (!JawnLauncher.getJawnLoopback(this) || url == null || !url.startsWith("https://127.0.0.1")) return;
            String domain = JawnLauncher.getJawnDomain(this);
            if (domain.isEmpty()) return;
            int port = JawnLauncher.getJawnPort(this);
            CookieManager cm = CookieManager.getInstance();
            String cookie = cm.getCookie("https://" + domain + ":" + port);
            if (cookie != null && !cookie.isEmpty()) {
                cm.setCookie("https://127.0.0.1:" + port, cookie);
            }
        } catch (Throwable ignored) {
            // a cookie we cannot copy only means the ticket has to mint one
        }
    }

    private boolean hasSession(String url) {
        try {
            String cookie = CookieManager.getInstance().getCookie(url);
            return cookie != null && cookie.indexOf("president=") >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Land on the manager. When jawn already answers, load straight in - the
     *  everyday case, where a splash would only flash. When it does not, show
     *  the logo-with-a-glow splash at once, carrying an Admin Panel button, and
     *  keep waiting in the background: the moment jawn answers, the view
     *  replaces the splash. A machine left waiting still has the button, so it
     *  is never just a dead screen. */
    private void loadWhenReady(final String url) {
        gateFallback = false;
        copySessionToLoopback(url);
        final int generation = ++loadGeneration;
        final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        // A serving tree answers in milliseconds: load straight in and never
        // show the splash. The logo appears only when the port has not answered
        // after a beat, so the everyday launch is not a flash of splash.
        final Runnable splash = new Runnable() {
            public void run() {
                if (generation != loadGeneration) return;
                showSplash();
                splashStatus("Starting the house...");
            }
        };
        ui.postDelayed(splash, 700);
        // The probe is a network call and a start is a fork, so both stay off
        // the UI thread. The wait is patient: a phone thawing from a freeze, or
        // a tree whose two workers are both mid-request, can lose a 400 ms
        // connect. Loading a page into a view that then sits black was the
        // minute-long blank screen; the splash carries the Admin Panel button,
        // and a tree that never comes up still gets the page (its own error
        // opens the dashboard) at the deadline.
        new Thread(new Runnable() {
            public void run() {
                boolean up = JawnLauncher.jawnIsUp(JawnWebViewActivity.this, 1500);
                if (!up) {
                    // The master check inside startJawn keeps this from ever
                    // becoming a second tree while one is merely asleep.
                    JawnLauncher.startJawn(JawnWebViewActivity.this);
                }
                long deadline = System.currentTimeMillis() + 90000L;
                while (!up && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                    if (generation != loadGeneration) return;
                    up = JawnLauncher.jawnIsUp(JawnWebViewActivity.this, 1500);
                }
                ui.removeCallbacks(splash);
                ui.post(new Runnable() {
                    public void run() {
                        if (generation != loadGeneration || web == null) return;
                        web.loadUrl(url);
                    }
                });
            }
        }, "jawn-launch").start();
    }

    /** The logo-with-a-glow splash (assets/splash.html), shown while jawn is
     *  being reached; its Admin Panel button is window.JawnAdmin.open(). */
    private void showSplash() {
        runOnUiThread(() -> {
            try { web.loadUrl("file:///android_asset/splash.html"); } catch (Throwable ignored) { }
        });
    }

    /** Nudge the splash's status line (a no-op when the splash is not up).
     *  The last message is kept so the splash can show it again after a
     *  reload, and newlines survive the trip into the page. */
    private void splashStatus(String text) {
        if (text == null || text.isEmpty()) return;
        lastSplashStatus = text;
        String escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
        runJs("window.jawnSplashStatus && window.jawnSplashStatus(\"" + escaped + "\");");
    }

    /** The administration panel (the dashboard): what to show when the view
     *  cannot load, and where the start menu's admin gear goes. */
    private void openDashboard(boolean andFinish) {
        startActivity(new android.content.Intent(this, JawnDashboardActivity.class));
        if (andFinish) finish();
    }

    /** window.JawnMedia - the page tells the app when audio/video is playing.
     *  The music player calls playing(true) on a track and playing(false) a
     *  few seconds after a real stop; while it is true the activity does not
     *  pause its WebView, so playback continues with the screen off or the app
     *  in the background. */
    public class JawnMedia {
        @android.webkit.JavascriptInterface
        public void playing(final boolean playing) {
            mediaPlaying = playing;
            if (!playing && !isResumed) {
                runOnUiThread(() -> {
                    if (!isResumed && web != null) {
                        web.onPause();
                        web.pauseTimers();
                    }
                });
            }
        }
    }

    /** window.JawnAdmin - the web start menu's admin gear calls open(), the
     *  Android counterpart of the desktop view's `jawnos` message handler. */
    public class AdminBridge {
        @android.webkit.JavascriptInterface
        public void open() {
            runOnUiThread(() -> openDashboard(false));
        }

        @android.webkit.JavascriptInterface
        public void retry() {
            runOnUiThread(() -> {
                if (firstRun) {
                    beginFirstRun();
                    return;
                }
                gateFallback = false;
                loadWhenReady(destination());
            });
        }
    }

    /** window.JawnOverlay - the manager page hands its layout report to the
     *  floating window in the same process, so the face moves on the same
     *  frame instead of waiting for the overlay's own poll. */
    public static class CompanionLayoutBridge {
        @android.webkit.JavascriptInterface
        public void layout(String json) {
            JawnCompanionOverlay.applyLayout(json);
        }

        /** The page's own surface menu tells the native window about adaptive
         *  the moment it is chosen, so the hand-over is not left to a poll. */
        @android.webkit.JavascriptInterface
        public void surface(String value) {
            JawnCompanionOverlay.setSurface(value);
        }
    }

    /** window.JawnDisplay - the full display and where this WebView sits on it,
     *  in physical pixels, so gaze calibration maps dots to the true screen. */
    public class DisplayBridge {
        @android.webkit.JavascriptInterface
        public String metrics() {
            try {
                int[] full = JawnDisplayMetrics.fullSize(JawnWebViewActivity.this);
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("width", full[0]);
                out.put("height", full[1]);
                out.put("density", getResources().getDisplayMetrics().density);
                if (web != null) {
                    int[] loc = new int[2];
                    web.getLocationOnScreen(loc);
                    out.put("pageLeft", loc[0]);
                    out.put("pageTop", loc[1]);
                    out.put("pageWidth", Math.max(1, web.getWidth()));
                    out.put("pageHeight", Math.max(1, web.getHeight()));
                }
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    /**
     * Put the native-take control on the Studio page, once.
     *
     * The release build has WebView debugging off, so the page itself is the
     * only console: this panel starts and stops a take, polls the engine's own
     * status and prints the final report (and the backends JSON) where a person
     * - and the build gate's screenshot - can read it. It rides the existing
     * onPageFinished/evaluateJavascript path, never a second WebViewClient, and
     * returns on any page that is not Studio.
     */
    private void injectStudioAudioPanel(WebView view) {
        view.evaluateJavascript(STUDIO_PANEL_JS, null);
    }

    private static final String STUDIO_PANEL_JS = """
            (function(){
            try{
              if(location.pathname==='/manager/studio'||location.pathname.indexOf('/manager/studio/')===0)return;
              if(!window.JawnAudioEngine)return;
              if(document.getElementById('jawn_native_panel'))return;
              var NL=String.fromCharCode(10);
              var T=function(text){
                try{return (window.jawnosT&&window.jawnosT(text))||text;}catch(e){return text;}
              };
              var panel=document.createElement('div');
              panel.id='jawn_native_panel';
              panel.style.cssText='position:fixed;right:10px;bottom:10px;z-index:2147483647;width:300px;max-height:62vh;overflow:auto;background:rgba(20,20,20,0.95);color:#f2f2f2;border:1px solid #666;border-radius:8px;padding:8px 10px;font:12px/1.35 monospace;box-shadow:0 4px 18px rgba(0,0,0,0.55)';
              var heading=document.createElement('div');
              heading.style.cssText='display:flex;justify-content:space-between;align-items:center;gap:8px;font-weight:bold;font-size:13px;margin-bottom:6px;cursor:pointer';
              var headingText=document.createElement('span');
              headingText.textContent=T('Studio audio');
              var headingToggle=document.createElement('span');
              headingToggle.id='jawn_native_panel_toggle';
              headingToggle.textContent='+';
              headingToggle.style.cssText='padding:0 6px';
              heading.appendChild(headingText);
              heading.appendChild(headingToggle);
              panel.appendChild(heading);
              var usbTakeHeading=document.createElement('div');
              usbTakeHeading.textContent=T('USB take (direct)');
              usbTakeHeading.style.cssText='font-weight:bold;margin:0 0 4px';
              panel.appendChild(usbTakeHeading);
              var usbDeviceRow=document.createElement('div');
              usbDeviceRow.style.cssText='display:flex;gap:6px;align-items:center;margin-bottom:6px';
              var usbTakeDevice=document.createElement('div');
              usbTakeDevice.id='jawn_usb_take_device';
              usbTakeDevice.textContent=T('checking for a USB audio input...');
              usbTakeDevice.style.cssText='flex:1;white-space:pre-wrap;word-break:break-word;color:#cfcfcf';
              usbDeviceRow.appendChild(usbTakeDevice);
              var usbDeviceRefresh=document.createElement('button');
              usbDeviceRefresh.textContent=T('Refresh');
              usbDeviceRefresh.style.cssText='padding:2px 6px';
              usbDeviceRow.appendChild(usbDeviceRefresh);
              panel.appendChild(usbDeviceRow);
              var usbBufferRow=document.createElement('div');
              usbBufferRow.style.cssText='display:flex;gap:6px;align-items:center;margin-bottom:6px';
              var usbBufferLabel=document.createElement('div');
              usbBufferLabel.textContent=T('Monitor buffer (ms)');
              usbBufferLabel.style.cssText='flex:1';
              usbBufferRow.appendChild(usbBufferLabel);
              var usbTakeBuffer=document.createElement('select');
              usbTakeBuffer.id='jawn_usb_take_buffer';
              usbTakeBuffer.style.cssText='background:#111;color:#f2f2f2;border:1px solid #666';
              var bufferValues=[8,4,2];
              for(var b=0;b<bufferValues.length;b++){
                var bufferOption=document.createElement('option');
                bufferOption.value=String(bufferValues[b]);
                bufferOption.textContent=String(bufferValues[b])+' ms';
                if(bufferValues[b]===8)bufferOption.selected=true;
                usbTakeBuffer.appendChild(bufferOption);
              }
              usbBufferRow.appendChild(usbTakeBuffer);
              panel.appendChild(usbBufferRow);
              var usbTakeRow=document.createElement('div');
              usbTakeRow.style.cssText='display:flex;gap:6px;margin-bottom:6px';
              var usbTakeStart=document.createElement('button');
              usbTakeStart.textContent=T('Start USB take');
              usbTakeStart.style.cssText='flex:1;padding:4px 6px';
              var usbTakeStop=document.createElement('button');
              usbTakeStop.textContent=T('Stop USB take');
              usbTakeStop.disabled=true;
              usbTakeStop.style.cssText='flex:1;padding:4px 6px';
              usbTakeRow.appendChild(usbTakeStart);
              usbTakeRow.appendChild(usbTakeStop);
              panel.appendChild(usbTakeRow);
              var usbTakeLine=document.createElement('pre');
              usbTakeLine.id='jawn_usb_take_result';
              usbTakeLine.style.cssText='white-space:pre-wrap;word-break:break-word;margin:0 0 6px;max-height:24vh;overflow:auto;font:11px/1.3 monospace;color:#cfcfcf';
              panel.appendChild(usbTakeLine);
              var nativeHeading=document.createElement('div');
              nativeHeading.textContent=T('Native take (Android audio)');
              nativeHeading.style.cssText='font-weight:bold;margin:8px 0 2px;border-top:1px solid #555;padding-top:6px';
              panel.appendChild(nativeHeading);
              var nativeHint=document.createElement('div');
              nativeHint.textContent=T("Uses Android's audio path, not the UM2 direct path.");
              nativeHint.style.cssText='margin:0 0 4px;color:#b9b9b9';
              panel.appendChild(nativeHint);
              var inputLabel=document.createElement('div');
              inputLabel.textContent=T('Input');
              inputLabel.style.cssText='margin:4px 0 2px';
              panel.appendChild(inputLabel);
              var select=document.createElement('select');
              select.id='jawn_native_device';
              select.style.cssText='width:100%;margin-bottom:6px;background:#111;color:#f2f2f2;border:1px solid #666';
              var own=document.createElement('option');
              own.value='-1';
              own.textContent=T('This phone microphone (default)');
              select.appendChild(own);
              var inputList=[];
              try{
                var found=JSON.parse(JawnAudioEngine.devices());
                if(found&&found.devices){
                  inputList=found.devices;
                  for(var i=0;i<found.devices.length;i++){
                    var device=found.devices[i];
                    var option=document.createElement('option');
                    option.value=String(device.id);
                    option.textContent=String(device.name||('input '+device.id))
                      +(device.usb?' [USB]':'')+' #'+device.id
                      +' ('+(device.typeName||device.type)+')';
                    select.appendChild(option);
                  }
                }
              }catch(e){}
              panel.appendChild(select);
              var secondsLabel=document.createElement('div');
              secondsLabel.textContent=T('Seconds');
              secondsLabel.style.cssText='margin:4px 0 2px';
              panel.appendChild(secondsLabel);
              var seconds=document.createElement('input');
              seconds.id='jawn_native_seconds';
              seconds.type='number';
              seconds.min='1';
              seconds.value='600';
              seconds.style.cssText='width:100%;margin-bottom:6px;background:#111;color:#f2f2f2;border:1px solid #666;padding:2px 4px;box-sizing:border-box';
              panel.appendChild(seconds);
              var planLabel=document.createElement('div');
              planLabel.textContent=T('Take through');
              planLabel.style.cssText='margin:4px 0 2px';
              panel.appendChild(planLabel);
              var planSelect=document.createElement('select');
              planSelect.id='jawn_native_plan';
              planSelect.style.cssText='width:100%;margin-bottom:6px;background:#111;color:#f2f2f2;border:1px solid #666';
              var rawOption=document.createElement('option');
              rawOption.value='';
              rawOption.textContent=T('Raw (no strip)');
              planSelect.appendChild(rawOption);
              var fixtureOption=document.createElement('option');
              fixtureOption.value='fixture';
              fixtureOption.textContent=T('Tone + delay fixture');
              planSelect.appendChild(fixtureOption);
              panel.appendChild(planSelect);
              var row=document.createElement('div');
              row.style.cssText='display:flex;gap:6px;margin-bottom:6px';
              var startButton=document.createElement('button');
              startButton.textContent=T('Start');
              startButton.style.cssText='flex:1;padding:4px 6px';
              var stopButton=document.createElement('button');
              stopButton.textContent=T('Stop');
              stopButton.disabled=true;
              stopButton.style.cssText='flex:1;padding:4px 6px';
              row.appendChild(startButton);
              row.appendChild(stopButton);
              panel.appendChild(row);
              var rtHeading=document.createElement('div');
              rtHeading.textContent=T('Round trip');
              rtHeading.style.cssText='font-weight:bold;margin:8px 0 4px;border-top:1px solid #555;padding-top:6px';
              panel.appendChild(rtHeading);
              var rtInputLabel=document.createElement('div');
              rtInputLabel.textContent=T('Round trip input');
              rtInputLabel.style.cssText='margin:4px 0 2px';
              panel.appendChild(rtInputLabel);
              var rtInput=document.createElement('select');
              rtInput.id='jawn_roundtrip_input';
              rtInput.style.cssText='width:100%;margin-bottom:6px;background:#111;color:#f2f2f2;border:1px solid #666';
              panel.appendChild(rtInput);
              var rtOutputLabel=document.createElement('div');
              rtOutputLabel.textContent=T('Round trip output');
              rtOutputLabel.style.cssText='margin:4px 0 2px';
              panel.appendChild(rtOutputLabel);
              var rtOutput=document.createElement('select');
              rtOutput.id='jawn_roundtrip_output';
              rtOutput.style.cssText='width:100%;margin-bottom:6px;background:#111;color:#f2f2f2;border:1px solid #666';
              panel.appendChild(rtOutput);
              var rtRow=document.createElement('div');
              rtRow.style.cssText='display:flex;gap:6px;margin-bottom:6px';
              var rtButton=document.createElement('button');
              rtButton.textContent=T('Measure round trip');
              rtButton.style.cssText='flex:1;padding:4px 6px';
              rtRow.appendChild(rtButton);
              panel.appendChild(rtRow);
              var rtLine=document.createElement('pre');
              rtLine.id='jawn_roundtrip_result';
              rtLine.style.cssText='white-space:pre-wrap;word-break:break-word;margin:0 0 6px;max-height:24vh;overflow:auto;font:11px/1.3 monospace;color:#cfcfcf';
              panel.appendChild(rtLine);
              var usbHeading=document.createElement('div');
              usbHeading.textContent=T('USB probe');
              usbHeading.style.cssText='font-weight:bold;margin:8px 0 4px;border-top:1px solid #555;padding-top:6px';
              panel.appendChild(usbHeading);
              var usbRow=document.createElement('div');
              usbRow.style.cssText='display:flex;gap:6px;margin-bottom:6px';
              var usbButton=document.createElement('button');
              usbButton.textContent=T('USB probe');
              usbButton.style.cssText='flex:1;padding:4px 6px';
              usbRow.appendChild(usbButton);
              panel.appendChild(usbRow);
              var usbLine=document.createElement('pre');
              usbLine.id='jawn_usb_probe_result';
              usbLine.style.cssText='white-space:pre-wrap;word-break:break-word;margin:0 0 6px;max-height:28vh;overflow:auto;font:11px/1.3 monospace;color:#cfcfcf';
              panel.appendChild(usbLine);
              var line=document.createElement('pre');
              line.id='jawn_native_status';
              line.style.cssText='white-space:pre-wrap;word-break:break-word;margin:0;max-height:32vh;overflow:auto;font:11px/1.3 monospace;color:#cfcfcf';
              panel.appendChild(line);
              // Everything after the heading is the panel's body, so the whole
              // block folds into a bar along the bottom edge. The controls are
              // moved, not rebuilt: every id the pollers read still exists.
              var panelBody=document.createElement('div');
              panelBody.id='jawn_native_panel_body';
              while(heading.nextSibling){panelBody.appendChild(heading.nextSibling);}
              panel.appendChild(panelBody);
              var panelBase='z-index:2147483647;background:rgba(20,20,20,0.95);color:#f2f2f2;border:1px solid #666;border-radius:8px;font:12px/1.35 monospace;box-shadow:0 4px 18px rgba(0,0,0,0.55)';
              var panelMinified=true;
              try{panelMinified=window.localStorage.getItem('jawn_native_panel_min')!=='0';}catch(e){}
              var applyPanelMode=function(){
                if(panelMinified){
                  // A small round dot in the corner, not a bar across the screen:
                  // it leaves the whole width free and one tap brings the tests back.
                  panel.style.cssText='position:fixed;right:10px;bottom:10px;width:44px;height:44px;'+panelBase+';padding:0;border-radius:50%;overflow:hidden';
                  panelBody.style.display='none';
                  headingText.style.display='none';
                  heading.style.cssText='display:flex;align-items:center;justify-content:center;width:44px;height:44px;margin:0;cursor:pointer';
                  headingToggle.textContent='+';
                  headingToggle.style.cssText='padding:0;font-size:20px;line-height:1';
                  headingToggle.setAttribute('aria-label',T('Show the audio test panel'));
                }else{
                  panel.style.cssText='position:fixed;right:10px;bottom:10px;width:300px;max-height:62vh;overflow:auto;'+panelBase+';padding:8px 10px';
                  panelBody.style.display='';
                  headingText.style.display='';
                  heading.style.cssText='display:flex;justify-content:space-between;align-items:center;gap:8px;font-weight:bold;font-size:13px;margin-bottom:6px;cursor:pointer';
                  headingToggle.textContent='-';
                  headingToggle.style.cssText='padding:0 6px';
                  headingToggle.setAttribute('aria-label',T('Collapse the audio test panel'));
                }
              };
              heading.onclick=function(){
                panelMinified=!panelMinified;
                try{window.localStorage.setItem('jawn_native_panel_min',panelMinified?'1':'0');}catch(e){}
                applyPanelMode();
              };
              applyPanelMode();
              document.body.appendChild(panel);
              var defaultOption=function(value,label){
                var option=document.createElement('option');
                option.value=value;
                option.textContent=label;
                return option;
              };
              var fillDevices=function(node,list,defaultText){
                try{node.appendChild(defaultOption('-1',T(defaultText)));}catch(e){}
                for(var i=0;i<list.length;i++){
                  var entry=list[i];
                  node.appendChild(defaultOption(String(entry.id),
                    String(entry.name||('device '+entry.id))
                    +(entry.usb?' [USB]':'')+' #'+entry.id
                    +' ('+(entry.typeName||entry.type)+')'));
                }
              };
              fillDevices(rtInput,inputList,'This phone microphone (default)');
              var outputList=[];
              try{
                if(typeof JawnAudioEngine.outputs==='function'){
                  var foundOut=JSON.parse(JawnAudioEngine.outputs());
                  if(foundOut&&foundOut.outputs)outputList=foundOut.outputs;
                }
              }catch(e){}
              fillDevices(rtOutput,outputList,'This phone speaker (default)');
              var usbDeviceText=function(raw){
                var parsed=null;
                try{parsed=JSON.parse(raw);}catch(e){parsed=null;}
                if(!parsed)return String(raw);
                if(parsed.ok&&parsed.device){
                  var d=parsed.device;
                  var vid=('0000'+Number(d.vendorId||0).toString(16)).slice(-4);
                  var pid=('0000'+Number(d.productId||0).toString(16)).slice(-4);
                  return T('USB audio')+': '+vid+'/'+pid
                    +'  '+String(d.deviceName||'')
                    +'  '+T('permission')+': '+(d.permission?T('granted'):T('not granted'));
                }
                return String(parsed.error||T('no USB audio input is attached'));
              };
              var refreshUsbDevice=function(){
                var raw;
                try{
                  raw=(typeof JawnAudioEngine.usbAudioDevice==='function')
                    ?JawnAudioEngine.usbAudioDevice()
                    :'{"ok":false,"error":"this app build has no USB device report"}';
                }catch(e){raw='{"ok":false,"error":"USB device report failed: "+e}';}
                usbTakeDevice.textContent=usbDeviceText(raw);
              };
              usbDeviceRefresh.onclick=function(){refreshUsbDevice();};
              refreshUsbDevice();
              var reloadInputs=function(){
                var list=null;
                try{
                  var again=JSON.parse(JawnAudioEngine.devices());
                  if(again&&again.devices)list=again.devices;
                }catch(e){}
                if(!list)return;
                var chosen=select.value;
                while(select.firstChild)select.removeChild(select.firstChild);
                var againOwn=document.createElement('option');
                againOwn.value='-1';
                againOwn.textContent=T('This phone microphone (default)');
                select.appendChild(againOwn);
                for(var i=0;i<list.length;i++){
                  var entry=list[i];
                  var option=document.createElement('option');
                  option.value=String(entry.id);
                  option.textContent=String(entry.name||('input '+entry.id))
                    +(entry.usb?' [USB]':'')+' #'+entry.id
                    +' ('+(entry.typeName||entry.type)+')';
                  select.appendChild(option);
                }
                for(var j=0;j<select.options.length;j++){
                  if(select.options[j].value===chosen){select.value=chosen;break;}
                }
              };

              panel.style.display='none';
              var studioWindow=function(){
                var node=document.getElementById('studio');
                if(!node)node=document.querySelector('.window[data-app="studio"]');
                if(!node)return false;
                return !!(node.offsetWidth||node.offsetHeight||node.getClientRects().length);
              };
              var wasVisible=false;
              var syncPanel=function(){
                var visible=studioWindow();
                panel.style.display=visible?'block':'none';
                if(visible&&!wasVisible){
                  // A device plugged after injection must appear here.
                  reloadInputs();
                  refreshUsbDevice();
                }
                wasVisible=visible;
              };
              syncPanel();
              var observer=null;
              try{
                observer=new MutationObserver(syncPanel);
                observer.observe(document.body,{childList:true,subtree:true,attributes:true,attributeFilter:['style','class']});
              }catch(e){}

              var timer=null, stopping=false, sawStarted=false, ticks=0, backends='', roundTripTimer=null;
              var fixturePlanText='';
              var show=function(text){line.textContent=String(text);};
              var loadedText='';
              try{loadedText=JawnAudioEngine.load();}catch(e){loadedText='load failed: '+e;}
              try{
                var loaded=JSON.parse(loadedText);
                backends=(loaded&&loaded.backends!==undefined)
                  ?JSON.stringify(loaded.backends):String(loadedText);
              }catch(e){backends=String(loadedText);}
              try{
                var candidate=String(JawnAudioEngine.fixturePlan()||'');
                if(candidate.charAt(0)==='{')fixturePlanText=candidate;
              }catch(e){}
              if(!fixturePlanText){
                fixtureOption.disabled=true;
                fixtureOption.textContent=T('Tone + delay fixture (not in this build)');
              }
              show('backends: '+backends+NL+'plan fixture: '+(fixturePlanText||'unavailable'));

              var describe=function(report){
                var lines=['backends: '+backends];
                var parsed=null;
                try{parsed=JSON.parse(report);}catch(e){}
                if(parsed){
                  var keep=['ok','error','state','backend','device','sharing','performance',
                    'rate','frames','buffer','channels','xruns','frames_captured','peak','plan','take'];
                  for(var i=0;i<keep.length;i++){
                    if(parsed[keep[i]]!==undefined)lines.push(keep[i]+': '+parsed[keep[i]]);
                  }
                  lines.push('report: '+String(report));
                }else{
                  lines.push('report: '+String(report));
                }
                return lines.join(NL);
              };

              var stopOnce=function(reason){
                if(stopping)return;
                stopping=true;
                if(timer){clearInterval(timer);timer=null;}
                stopButton.disabled=true;
                startButton.disabled=false;
                var report;
                try{report=JawnAudioEngine.stop();}
                catch(e){report='{"ok":0,"error":"stop failed"}';}
                show((reason?reason+NL:'')+describe(report));
              };

              var tick=function(){
                if(stopping)return;
                ticks++;
                var raw;
                try{raw=JawnAudioEngine.status();}
                catch(e){stopOnce('status failed: '+e);return;}
                var parsed=null;
                try{parsed=JSON.parse(raw);}catch(e){}
                var state=(parsed&&parsed.state)?String(parsed.state):'';
                if(parsed&&parsed.ok&&state==='started'){
                  sawStarted=true;
                  show('recording'+NL+'status: '+String(raw));
                  return;
                }
                if(sawStarted){stopOnce(null);return;}
                if(parsed&&(parsed.ok===false||parsed.ok===0)
                    &&String(parsed.error||'').indexOf('no take has started')<0){
                  stopOnce('the engine refused: '+String(raw));
                  return;
                }
                if(ticks<6){show('waiting for the engine'+NL+'status: '+String(raw));return;}
                stopOnce('the take never reported started');
              };

              startButton.onclick=function(){
                if(timer)return;
                stopping=false;
                sawStarted=false;
                ticks=0;
                var id=select.value||'-1';
                var secs=seconds.value||'600';
                var plan='';
                if(planSelect.value==='fixture'){
                  plan=fixturePlanText;
                  if(!plan){show('the tone+delay fixture is not in this build');return;}
                }
                var stamp=(new Date()).toISOString().replace(/[:.]/g,'-');
                var out='/sdcard/Download/jawnos-native-take-'+stamp+'.wav';
                var reply;
                try{
                  reply=(typeof JawnAudioEngine.startPlan==='function')
                    ?JawnAudioEngine.startPlan(id,secs,out,plan)
                    :JawnAudioEngine.start(id,secs,out);
                }
                catch(e){reply='{"ok":0,"error":"start failed"}';}
                var parsed=null;
                try{parsed=JSON.parse(reply);}catch(e){}
                if(parsed&&(parsed.ok===false||parsed.ok===0)){
                  show(describe(reply));
                  return;
                }
                startButton.disabled=true;
                stopButton.disabled=false;
                show('started'+NL+'file: '+out+NL+'plan: '+(plan||'raw')+NL+'answer: '+String(reply));
                timer=setInterval(tick,1000);
              };

              stopButton.onclick=function(){stopOnce(null);};

              var describeRoundTrip=function(raw,inId,outId){
                var out=['round trip: input '+inId+' -> output '+outId];
                var parsed=null;
                try{parsed=JSON.parse(raw);}catch(e){}
                if(parsed){
                  if(parsed.ok===true||parsed.ok===1){
                    if(parsed.round_trip_ms!==undefined){
                      out.push('round_trip_ms: '+parsed.round_trip_ms+' ms ('
                        +parsed.round_trip_frames+' frames)');
                    }
                    out.push('device_in: '+(parsed.device_in||'?')+' #'+parsed.device_in_id
                      +' / device_out: '+(parsed.device_out||'?')+' #'+parsed.device_out_id);
                    out.push('sharing: '+(parsed.sharing_in||'?')+' -> '+(parsed.sharing_out||'?')
                      +' | performance: '+(parsed.performance_in||'?')+' -> '+(parsed.performance_out||'?'));
                    out.push('buffer: '+(parsed.buffer_in||'?')+' -> '+(parsed.buffer_out||'?')
                      +' frames | xruns: '+(parsed.xruns_in||0)+' -> '+(parsed.xruns_out||0)
                      +' | rate: '+(parsed.rate||'?'));
                    if(parsed.file)out.push('file: '+parsed.file);
                  }else if(parsed.error){
                    out.push('error: '+String(parsed.error));
                  }
                }
                out.push('report: '+String(raw));
                return out.join(NL);
              };
              rtButton.onclick=function(){
                if(roundTripTimer)return;
                var inId=rtInput.value||'-1';
                var outId=rtOutput.value||'-1';
                var reply;
                try{
                  reply=(typeof JawnAudioEngine.roundtrip==='function')
                    ?JawnAudioEngine.roundtrip(inId,outId)
                    :'{"ok":0,"error":"this app build has no round-trip probe"}';
                }catch(e){reply='{"ok":0,"error":"round trip failed: '+e+'"}';}
                var parsed=null;
                try{parsed=JSON.parse(reply);}catch(e){}
                if(parsed&&(parsed.ok===false||parsed.ok===0)){
                  rtLine.textContent=describeRoundTrip(reply,inId,outId);
                  return;
                }
                rtButton.disabled=true;
                rtLine.textContent='measuring input '+inId+' -> output '+outId+NL+String(reply);
                var waits=0;
                roundTripTimer=setInterval(function(){
                  waits++;
                  var raw;
                  try{raw=JawnAudioEngine.roundtripStatus();}
                  catch(e){raw='{"ok":0,"error":"round trip status failed"}';}
                  var state=null;
                  try{state=JSON.parse(raw);}catch(e){}
                  if(state&&state.ok&&state.state==='started'){
                    if(waits<24)return;
                    raw='{"ok":0,"error":"the round trip never reported a result"}';
                  }
                  if(roundTripTimer){clearInterval(roundTripTimer);roundTripTimer=null;}
                  rtButton.disabled=false;
                  rtLine.textContent=describeRoundTrip(raw,inId,outId);
                },250);
              };

              var usbTimer=null;
              var describeUsb=function(raw){
                var parsed=null;
                try{parsed=JSON.parse(raw);}catch(e){}
                if(!parsed)return String(raw);
                var lines=['state: '+(parsed.state||'?')+'  ok: '+(parsed.ok===true||parsed.ok===1)];
                if(parsed.device){
                  lines.push('device: '+parsed.device.vendorId+'/'+parsed.device.productId
                    +' '+String(parsed.device.deviceName||''));
                }
                var rows=parsed.claims||[];
                for(var i=0;i<rows.length;i++){
                  lines.push('claim '+rows[i].id+': '+(rows[i].ok?'ok':'FAILED')
                    +(rows[i].error?(' - '+rows[i].error):''));
                }
                var alts=parsed.alt_sets||[];
                for(var j=0;j<alts.length;j++){
                  lines.push('alt '+alts[j].id+'/'+alts[j].alt+': '+(alts[j].ok?'ok':'FAILED'));
                }
                var sel=parsed.selected||[];
                for(var s=0;s<sel.length;s++){
                  var eps=sel[s].endpoints||[];
                  var shown=[];
                  for(var t=0;t<eps.length;t++){
                    shown.push('0x'+Number(eps[t].address).toString(16)
                      +'/'+String(eps[t].direction)+'/'+eps[t].maxPacketSize);
                  }
                  lines.push('selected iface '+sel[s].interface+' alt '+sel[s].alt
                    +' ep '+shown.join(','));
                }
                var atts=parsed.rate_attempts||[];
                for(var u=0;u<atts.length;u++){
                  var at=atts[u];
                  var target=(at.recipient==='interface')
                    ?('iface '+at.interface):('ep 0x'+Number(at.endpoint).toString(16));
                  lines.push('rate alt '+at.alt+' '+at.recipient+' '+target
                    +': SET '+at.set_return+' GET '+at.get_return
                    +' raw '+at.raw+' -> '+((at.hz&&at.hz>0)?(at.hz+' Hz'):'no value'));
                }
                if(parsed.message)lines.push(String(parsed.message));
                if(parsed.error)lines.push('error: '+String(parsed.error));
                if(parsed.file)lines.push('file: '+String(parsed.file));
                lines.push('');
                lines.push(String(raw));
                return lines.join(NL);
              };
              var usbWaiting=function(parsed){
                return !!(parsed&&(parsed.state==='detecting'||parsed.state==='requesting'
                  ||parsed.state==='running'));
              };
              usbButton.onclick=function(){
                if(usbTimer)return;
                var reply;
                try{
                  reply=(typeof JawnAudioEngine.usbProbe==='function')
                    ?JawnAudioEngine.usbProbe()
                    :'{"ok":false,"state":"unsupported","error":"this app build has no USB probe"}';
                }catch(e){reply='{"ok":false,"state":"error","error":"USB probe failed: '+e+'"}';}
                usbLine.textContent=describeUsb(reply);
                var parsed=null;
                try{parsed=JSON.parse(reply);}catch(e){}
                if(!usbWaiting(parsed))return;
                usbButton.disabled=true;
                var waits=0;
                usbTimer=setInterval(function(){
                  waits++;
                  var raw;
                  try{raw=JawnAudioEngine.usbProbeStatus();}
                  catch(e){raw='{"ok":false,"error":"USB probe status failed"}';}
                  usbLine.textContent=describeUsb(raw);
                  var now=null;
                  try{now=JSON.parse(raw);}catch(e){}
                  var still=usbWaiting(now);
                  if(still&&waits<240)return;
                  if(usbTimer){clearInterval(usbTimer);usbTimer=null;}
                  usbButton.disabled=false;
                  if(still){
                    usbLine.textContent=usbLine.textContent+NL
                      +'still waiting - answer the USB permission dialog, then tap USB probe again';
                  }
                },500);
              };

              var usbTakeTimer=null;
              var describeUsbTake=function(raw){
                var parsed=null;
                try{parsed=JSON.parse(raw);}catch(e){}
                if(!parsed)return String(raw);
                var lines=['state: '+(parsed.state||'?')+'  ok: '+(parsed.ok===true||parsed.ok===1)];
                if(parsed.error)lines.push('error: '+String(parsed.error));
                if(parsed.frames_captured!==undefined){
                  lines.push('frames: '+parsed.frames_captured
                    +(parsed.frames_written!==undefined?(' written: '+parsed.frames_written):''));
                }
                if(parsed.packets_in!==undefined){
                  lines.push('packets_in: '+parsed.packets_in
                    +(parsed.missed_in!==undefined?(' missed_in: '+parsed.missed_in):''));
                }
                if(parsed.underruns_out!==undefined||parsed.dropped_out!==undefined){
                  lines.push('underruns_out: '+(parsed.underruns_out||0)
                    +'  dropped_out: '+(parsed.dropped_out||0));
                }
                if(parsed.underruns_out_start!==undefined){
                  lines.push('underruns_out_start: '+parsed.underruns_out_start);
                }
                if(parsed.monitor_ms!==undefined)lines.push('monitor_ms: '+parsed.monitor_ms);
                if(parsed.in_delivery_ms!==undefined)lines.push('in_delivery_ms: '+parsed.in_delivery_ms);
                if(parsed.monitor_fill_max_ms!==undefined)lines.push('fill_max: '+parsed.monitor_fill_max_ms);
                if(parsed.high_water_ms!==undefined)lines.push('fifo: '+parsed.high_water_ms);
                if(parsed.out_ms!==undefined)lines.push('sent: '+parsed.out_ms);
                if(parsed.out_lag_ms!==undefined)lines.push('lag: '+parsed.out_lag_ms);
                if(parsed.out_rate&&parsed.out_rate.hz!==undefined){
                  lines.push('out_rate: '+parsed.out_rate.hz+' Hz');
                }
                if(parsed.peak!==undefined)lines.push('peak: '+parsed.peak);
                if(parsed.take)lines.push('take: '+String(parsed.take));
                if(parsed.file)lines.push('file: '+String(parsed.file));
                if(parsed.message)lines.push(String(parsed.message));
                lines.push('');
                lines.push(String(raw));
                return lines.join(NL);
              };
              usbTakeStart.onclick=function(){
                if(usbTakeTimer)return;
                var secs=seconds.value||'600';
                var plan='';
                if(planSelect.value==='fixture'){
                  plan=fixturePlanText;
                  if(!plan){usbTakeLine.textContent='the tone+delay fixture is not in this build';return;}
                }
                // Monitor depth: the label is the true OUT runway (out URBs x
                // packets). Every preset keeps the capture side at 8x2 (16 ms
                // of runway, 2 ms bursts) so a capture burst is smaller than
                // the high-water headroom; the OUT side becomes more, smaller
                // URBs at the same runway: 8 ms -> 4x2, 4 -> 4x1, 2 -> 2x1.
                // Two OUT URBs is the engine's floor, so a 1 ms request is the
                // same 2 ms 2x1 (monitor_ms is authoritative).
                var ms=parseInt(usbTakeBuffer.value,10);
                if(!(ms>0))ms=8;
                if(ms<2)ms=2;
                var shape=ms>=8?[8,2,4,2]:(ms>=4?[8,2,4,1]:[8,2,2,1]);
                var depth;
                try{
                  depth=(typeof JawnAudioEngine.usbDepth==='function')
                    ?JawnAudioEngine.usbDepth(String(shape[0]),String(shape[1]),String(shape[2]),String(shape[3]))
                    :'{"ok":0,"error":"this app build has no USB depth control"}';
                }catch(e){depth='{"ok":0,"error":"USB depth failed: "+e}';}
                var depthParsed=null;
                try{depthParsed=JSON.parse(depth);}catch(e){}
                if(depthParsed&&(depthParsed.ok===false||depthParsed.ok===0)){
                  usbTakeLine.textContent=describeUsbTake(depth);
                  return;
                }
                var reply;
                try{
                  reply=(typeof JawnAudioEngine.usbTake==='function')
                    ?JawnAudioEngine.usbTake(secs,plan)
                    :'{"ok":false,"state":"unsupported","error":"this app build has no USB take"}';
                }catch(e){reply='{"ok":false,"state":"error","error":"USB take failed: '+e+'"}';}
                usbTakeLine.textContent=describeUsbTake(reply);
                var parsed=null;
                try{parsed=JSON.parse(reply);}catch(e){}
                if(parsed&&(parsed.ok===false||parsed.ok===0))return;
                usbTakeStart.disabled=true;
                usbTakeStop.disabled=false;
                var waits=0;
                usbTakeTimer=setInterval(function(){
                  waits++;
                  var raw;
                  try{raw=JawnAudioEngine.usbTakeStatus();}
                  catch(e){raw='{"ok":0,"error":"USB take status failed"}';}
                  usbTakeLine.textContent=describeUsbTake(raw);
                  var now=null;
                  try{now=JSON.parse(raw);}catch(e){}
                  var state=now?String(now.state||''):'';
                  if(state==='started')return;
                  if(state==='detecting'||state==='opening'||state==='requesting'){
                    if(waits<240)return;
                    if(usbTakeTimer){clearInterval(usbTakeTimer);usbTakeTimer=null;}
                    usbTakeLine.textContent=usbTakeLine.textContent+NL
                      +'still waiting - answer the USB permission dialog, then tap Start USB take again';
                    return;
                  }
                  if(usbTakeTimer){clearInterval(usbTakeTimer);usbTakeTimer=null;}
                  usbTakeStart.disabled=false;
                  usbTakeStop.disabled=true;
                },500);
              };
              usbTakeStop.onclick=function(){
                if(usbTakeTimer){clearInterval(usbTakeTimer);usbTakeTimer=null;}
                var reply;
                try{reply=JawnAudioEngine.usbTakeStop();}
                catch(e){reply='{"ok":0,"error":"USB take stop failed"}';}
                usbTakeLine.textContent=describeUsbTake(reply);
                usbTakeStart.disabled=false;
                usbTakeStop.disabled=true;
              };

              window.addEventListener('pagehide',function(){
                if(observer){try{observer.disconnect();}catch(e){}}
                if(timer&&!stopping){try{JawnAudioEngine.stop();}catch(e){}}
                if(roundTripTimer){clearInterval(roundTripTimer);roundTripTimer=null;}
                if(usbTimer){clearInterval(usbTimer);usbTimer=null;}
                // The foreground service anchors the USB take; only the poll stops here, not the take.
                if(usbTakeTimer){clearInterval(usbTakeTimer);usbTakeTimer=null;}
              });
            }catch(e){try{console.warn('JawnAudioEngine panel: '+e);}catch(ignore){}}
            })();
            """;

    /** Run a script in the page (the NFC bridge posts events through here). */
    private void runJs(String script) {
        web.post(() -> web.evaluateJavascript(script, null));
    }

    protected void onResume() {
        super.onResume();
        isResumed = true;
        immersive();
        if (nfc != null) nfc.onResume();
        if (contacts != null) contacts.onResume();
        if (sensorsWanted && sensors != null) sensors.start();
        if (web != null) {
            // Resume the WebView's own timers. The page reconnects its own
            // sockets when it becomes visible again (websocket.js wakes on
            // visibilitychange/focus/pageshow/resume), so a full reload here only
            // lost the open windows and flashed the splash on every wake.
            web.resumeTimers();
            web.onResume();
            // Catch one update check up at once (timers were paused while
            // away), then keep the native 30s poll armed.
            pokeManagerHealthCheck();
            updatePollHandler.removeCallbacks(updatePoll);
            updatePollHandler.postDelayed(updatePoll, 30000);
            JawnCompanionOverlay.attachManager(web);
            JawnCompanionOverlay.webMeasureIfPending(web);
            JawnCompanionOverlay.onManagerFocus(this, hasWindowFocus());
        }
    }

    protected void onPause() {
        isResumed = false;
        JawnCompanionOverlay.onManagerFocus(this, false);
        if (nfc != null) nfc.onPause();
        if (contacts != null) contacts.onPause();
        if (sensors != null) {
            sensorsWanted = sensors.running();
            sensors.stop();
        }
        if (web != null) {
            // A playing track owns the WebView. Pausing it here (the screen
            // turning off, the app switched away from) stopped the music and
            // the queue with it; the page releases this through JawnMedia when
            // playback really ends, and the timers stop then.
            if (!mediaPlaying) {
                web.onPause();
                // Stop the page's timers entirely while it is off-screen rather
                // than letting the WebView keep them warm.
                web.pauseTimers();
            }
        }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
        JawnCompanionOverlay.onManagerFocus(this, hasFocus);
    }

    private void immersive() {
        // The admin panel's "Show the status and navigation bars" option keeps
        // the clock/battery/notification bar and the home/back buttons on
        // screen; otherwise the view fills the screen. The modern insets
        // controller alone drives both directions: the legacy visibility
        // flags are ignored for bar show/hide at this targetSdk (mixing
        // the two made them fight — nav hid, status stayed).
        try {
            View decor = getWindow().getDecorView();
            WindowInsetsControllerCompat ctl =
                WindowCompat.getInsetsController(getWindow(), decor);
            if (JawnLauncher.areSystemBarsShown(this)) {
                ctl.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_BARS_BY_TOUCH);
                ctl.show(WindowInsetsCompat.Type.systemBars());
            } else {
                // Legacy flags, then the controller's hide last: either
                // alone leaves one bar pinned on this device, together
                // both hide (and the controller's transient behaviour
                // still lets a swipe bring them back briefly).
                getWindow().getDecorView().setSystemUiVisibility(
                      View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                ctl.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                ctl.hide(WindowInsetsCompat.Type.systemBars());
            }
        } catch (Throwable ignored) { }
        // Regaining focus (returning from the permission screen, the tailnet
        // login, ...) can deliver a transient zero-inset pass; ask again so the
        // bars/cutout padding is never left at zero while the bars are shown.
        getWindow().getDecorView().requestApplyInsets();
    }

    /** A full-screen alarm intent brings the Clock over the lock screen. */
    private void showWhenLockedIfAsked(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_SHOW_WHEN_LOCKED, false)) return;
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        showWhenLockedIfAsked(intent);
        if (firstRun) {
            beginFirstRun();
            return;
        }
        // singleTask: a re-tap of the home screen icon brings this activity
        // forward without recreating it, so reload - a fresh ticket, or a jawn
        // that has since restarted, is picked up instead of the stale page.
        if (web != null) {
            // An explicit destination from the app itself - a deep link asking
            // for /phone?connect=me, say - wins over "you are already on the
            // manager": the whole point is to go somewhere else.
            String asked = trustedExtraUrl(intent);
            if (asked != null) {
                web.loadUrl(asked);
                return;
            }
            // Already on the destination: keep the view rather than reloading it.
            String current = web.getUrl();
            if (current != null && current.startsWith(JawnLauncher.getManagerUrl(this, JawnLauncher.getJawnPort(this)))) return;
            String url = destination();
            loadWhenReady(url);
        }
    }

    @Override
    public void onBackPressed() {
        final WebView page = web;
        if (page == null) {
            super.onBackPressed();
            return;
        }
        // The page's own keyboard is up: Back hides it, the way it does on a
        // phone, instead of walking the WebView's history out of the screen.
        JawnSoftKeyboard.hideIfOpen(page, () -> {
            // A window given the whole glass leaves it on Back before history
            // walks anywhere (the page's windowFullViewportBack, the same hook
            // the single-app activity reaches through jawnosAppBack). Asking
            // the page first keeps that true even where the entry the page
            // pushed is not the one history would pop.
            try {
                page.evaluateJavascript(
                    "(function(){try{"
                        + "var open=false;"
                        + "if(typeof jawnosTaskbarPanelOpenId!=='undefined'&&jawnosTaskbarPanelOpenId){open=true;"
                        + "if(typeof jawnosTaskbarPanelClose==='function'){jawnosTaskbarPanelClose();}}"
                        + "var p=document.getElementById('taskbar_workspaces_panel');"
                        + "if(p){var was=p.style.display;if(was!=='none'&&(p.classList.contains('open')||p.offsetParent)){open=true;p.style.display='none';p.classList.remove('open');}}"
                        + "var d=document.getElementById('desk_layer');"
                        + "if(d&&d.classList.contains('active')){open=true;d.classList.remove('active');}"
                        + "if(open){return 'panel';}"
                        + "if(typeof windowFullViewportBack==='function'&&windowFullViewportBack()){return 'viewport';}"
                        + "return 'none';}catch(e){return 'none';}})()",
                    value -> {
                        if (value != null && (value.contains("panel") || value.contains("viewport"))) return;
                        if (page.canGoBack()) page.goBack();
                        else backOut();
                    });
            } catch (Throwable t) {
                if (page.canGoBack()) page.goBack();
                else backOut();
            }
        });
    }

    private void backOut() {
        super.onBackPressed();
    }

    /** The house, on any of its names, keeps navigation in the app. */
    @Override
    protected void onDestroy() {
        updatePollHandler.removeCallbacks(updatePoll);
        loadGeneration++;
        if (speech != null) { speech.destroy(); speech = null; }
        if (audio != null) { audio.stop(); audio = null; }
        if (sensors != null) { sensors.destroy(); sensors = null; }
        JawnPhoneState.poster = null;
        super.onDestroy();
    }

    private boolean inHouse(String url) {
        // The house/loopback, plus the one peer host a valid launchTrusted()
        // token named for this activity instance. Never an unvalidated EXTRA_URL.
        return isTrustedHost(url);
    }

    /** Lets the page use the device's own camera and microphone: the web app
     *  drives getUserMedia and MediaRecorder directly (jp.js, studio.js), which
     *  a WebView refuses until the app grants the capture and holds the runtime
     *  permission. Also backs <input type=file> (onShowFileChooser), so a photo
     *  or a file picked from the page is the OS picker, not a dead control. */
    private class HouseChrome extends WebChromeClient {
        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(() -> {
                if (!inHouse(request.getOrigin().toString())) { request.deny(); return; }
                List<String> need = new ArrayList<>();
                for (String r : request.getResources()) {
                    String perm = null;
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) perm = Manifest.permission.CAMERA;
                    else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) perm = Manifest.permission.RECORD_AUDIO;
                    if (perm != null && Build.VERSION.SDK_INT >= 23
                        && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                        need.add(perm);
                    }
                }
                if (!need.isEmpty()) {
                    pendingPermission = request;
                    requestPermissions(need.toArray(new String[0]), REQ_PERMS);
                } else {
                    request.grant(request.getResources());
                }
            });
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (!inHouse(origin)) { callback.invoke(origin, false, false); return; }
            if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                // ask once; the answer is delivered in onRequestPermissionsResult
                if (pendingGeo == null) {
                    pendingGeo = callback;
                    pendingGeoOrigin = origin;
                    requestPermissions(new String[] {
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION }, REQ_GEO);
                } else {
                    callback.invoke(origin, false, false);
                }
                return;
            }
            callback.invoke(origin, true, false);
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (pendingFile != null) { pendingFile.onReceiveValue(null); }
            pendingFile = callback;
            try {
                startActivityForResult(params.createIntent(), REQ_FILE);
                return true;
            } catch (Throwable t) {
                pendingFile = null;
                return false;
            }
        }
    }

    /** The page asked for the GPS service: ask for the runtime permission once,
     *  then start it. The service itself never requests anything. */
    public void ensureLocationPermission() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            pendingLocationStart = true;
            requestPermissions(new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION }, REQ_LOC);
            return;
        }
        JawnLocationService.start(this, 0, -1);
    }

    /** The Studio page asked for the native stream: ask for the microphone
     *  once, then let the waiting start run. */
    public void ensureAudioPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            // The bridge is called on the WebView's JS thread; the prompt must
            // be raised on the UI thread.
            runOnUiThread(() -> requestPermissions(
                    new String[] { Manifest.permission.RECORD_AUDIO },
                    JawnAudioOboe.REQ_PERMS));
            return;
        }
        if (audio != null) audio.onPermissionResult();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (speech != null && speech.onPermissionResult(requestCode, permissions, results)) return;
        if (requestCode == JawnAudioOboe.REQ_PERMS) { if (audio != null) audio.onPermissionResult(); return; }
        if (requestCode == JawnContactsBridge.REQ_PERMS) { if (contacts != null) contacts.onPermissionResult(); return; }
        if (requestCode == REQ_LOC) {
            boolean locationOk = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (pendingLocationStart && locationOk) JawnLocationService.start(this, 0, -1);
            pendingLocationStart = false;
            return;
        }
        if (requestCode == REQ_GEO) {
            boolean geoOk = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (pendingGeo != null) { pendingGeo.invoke(pendingGeoOrigin, geoOk, false); pendingGeo = null; pendingGeoOrigin = null; }
            return;
        }
        if (requestCode != REQ_PERMS || pendingPermission == null) return;
        boolean granted = true;
        for (int r : results) { if (r != PackageManager.PERMISSION_GRANTED) granted = false; }
        if (granted) pendingPermission.grant(pendingPermission.getResources());
        else pendingPermission.deny();
        pendingPermission = null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (camera != null && camera.onActivityResult(requestCode, resultCode, data)) return;
        if (requestCode == REQ_FILE) {
            if (pendingFile != null) {
                pendingFile.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                pendingFile = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private class HouseClient extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            // A navigation ends whatever the old page was playing. The new page
            // says playing(true) again when a track actually starts.
            mediaPlaying = false;
            // The page that opened the native monitor is gone with it; a new
            // document must ask again rather than inherit a live microphone.
            if (audio != null) audio.stop();
            // The bridges belong to the house. An off-house main frame (a link
            // the manager opened, or a hostile URL) starts with none of them;
            // returning to the house re-attaches them.
            if (isHousePage(url)) {
                if (!bridgesAttached) attachBridges();
            } else {
                detachBridges();
            }
            updateNetworkAccess(view, url);
            super.onPageStarted(view, url, favicon);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            // the sms send and dial intents ride in as extras; hand them to the
            // page once (the chat opens on the number, the phone pad fills)
            injectLaunchExtras(view);
            // the splash may have loaded after the setup had already said
            // something; put the current line back on it
            if (url != null && url.startsWith("file:///android_asset/splash.html")
                    && lastSplashStatus != null) {
                splashStatus(lastSplashStatus);
            }
            if (migrateThenLoopback) {
                migrateThenLoopback = false;
                view.evaluateJavascript(
                    "(function(){try{var u=localStorage.getItem('device_uuid')||window.jawnLockedDevice||'';" +
                    "if(u&&window.JawnAppStorage)window.JawnAppStorage.set('device_uuid',u);}catch(e){}})();",
                    value -> {
                        String loop = JawnLauncher.getUiUrl(JawnWebViewActivity.this,
                                JawnLauncher.getJawnPort(JawnWebViewActivity.this));
                        copySessionToLoopback(loop);
                        view.loadUrl(loop);
                    });
                return;
            }
            // A lapsed session cookie makes the manager answer with the Gate and
            // the view sits on the login screen though a fresh ticket is on hand.
            // Spot the Gate, fall back to the ticket - re-armed whenever the
            // manager itself loads, so every lapse gets its own handover. If the
            // Gate still stands after that ticket, show the splash, whose Admin
            // Panel and Try again buttons always work, so the view is never
            // trapped.
            if (url == null) return;
            String manager = JawnLauncher.getManagerUrl(JawnWebViewActivity.this, JawnLauncher.getJawnPort(JawnWebViewActivity.this));
            if (!url.startsWith(manager)) return;
            view.evaluateJavascript("(document.title||'').trim().toLowerCase()==='gate'?'gate':'ok'", value -> {
                if (value == null) return;
                if (!value.contains("gate")) {
                    // The manager answered for real: re-arm the one-ticket
                    // fallback. Left spent, it made every lapse after the first
                    // go straight to the splash (the cookieless first request a
                    // woken WebView sends), with Try again as the only way out.
                    gateFallback = false;
                    injectStudioAudioPanel(view);
                    // The manager answered: honor this machine's surface. The
                    // page, the native overlay or adaptive (page while in
                    // front, overlay when not) all start from the same row.
                    JawnCompanionOverlay.attachManager(view);
                    JawnCompanionOverlay.converseIfPending(view);
                    JawnCompanionOverlay.webMeasureIfPending(view);
                    view.evaluateJavascript(
                        "(function(){var e=document.getElementById('thejawn_companion');"
                            + "return e?String(e.getAttribute('data-voice-surface')||'desktop'):'desktop';})()",
                        surface -> {
                            String chosen = surface == null ? "desktop" : surface.replace("\"", "");
                            if (!"webui".equals(chosen) && !"adaptive".equals(chosen)) {
                                chosen = "desktop";
                            }
                            JawnCompanionOverlay.setSurface(chosen);
                            if ("webui".equals(chosen)) {
                                view.evaluateJavascript(
                                    "window.jawnosCompanionOverlay && window.jawnosCompanionOverlay(false);", null);
                                JawnCompanionOverlay.hide(JawnWebViewActivity.this);
                                return;
                            }
                            if ("adaptive".equals(chosen)) {
                                JawnCompanionOverlay.onManagerFocus(
                                    JawnWebViewActivity.this,
                                    JawnWebViewActivity.this.hasWindowFocus());
                                return;
                            }
                            JawnCompanionOverlay.adopt(view);
                            JawnCompanionOverlay.show(JawnWebViewActivity.this);
                        });
                    return;
                }
                if (!gateFallback) {
                    gateFallback = true;
                    String ticket = JawnLauncher.getUiUrl(JawnWebViewActivity.this, JawnLauncher.getJawnPort(JawnWebViewActivity.this));
                    if (!ticket.equals(url)) { view.loadUrl(ticket); return; }
                }
                showSplash();
            });
        }

        // ---- the system's sms send and dial intents -------------------------
        // JawnComposeSmsActivity and JawnDialerActivity open this activity with
        // jawn_sms_number / jawn_sms_body / jawn_dial_number extras; the page
        // reads them once, through window.__jawnLaunchExtras, so a share-to-sms
        // opens the number's conversation and a dial intent fills the Phone pad.
        private void injectLaunchExtras(WebView view) {
            Intent in = getIntent();
            if (in == null) return;
            String smsNumber = in.getStringExtra("jawn_sms_number");
            String smsBody = in.getStringExtra("jawn_sms_body");
            String dialNumber = in.getStringExtra("jawn_dial_number");
            if (smsNumber == null && smsBody == null && dialNumber == null) return;
            in.removeExtra("jawn_sms_number");
            in.removeExtra("jawn_sms_body");
            in.removeExtra("jawn_dial_number");
            try {
                org.json.JSONObject j = new org.json.JSONObject();
                j.put("sms_number", smsNumber == null ? "" : smsNumber);
                j.put("sms_body", smsBody == null ? "" : smsBody);
                j.put("dial_number", dialNumber == null ? "" : dialNumber);
                String json = j.toString();
                String script = "window.__jawnLaunchExtras && window.__jawnLaunchExtras(" + json + ");";
                view.evaluateJavascript(script, null);
            } catch (Throwable t) {
                android.util.Log.e("JawnWebView", "extras: " + t);
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            String server = JawnTailnetController.controlUrl(JawnWebViewActivity.this);
            if (inHouse(url) || (server != null && !server.isEmpty() && url.startsWith(server))) return false;
            try {
                startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Throwable ignored) { }
            return true;
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            // A dead page is no use in its own screen. If the domain form could
            // not be reached for the one-time id move, go to loopback anyway
            // (the ticket may still mint a session); otherwise hand back to the
            // dashboard, which can start jawn and try again.
            if (request.isForMainFrame()) {
                if (migrateThenLoopback) {
                    migrateThenLoopback = false;
                    String loop = JawnLauncher.getUiUrl(JawnWebViewActivity.this,
                            JawnLauncher.getJawnPort(JawnWebViewActivity.this));
                    copySessionToLoopback(loop);
                    view.loadUrl(loop);
                    return;
                }
                openDashboard(true);
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            // The house serves its own certificate. Proceed only for a trusted
            // host whose leaf is the pinned house leaf (loopback excepted), never
            // for a host taken from the incoming URL or a substituted cert.
            if (isTrustedHost(error.getUrl())
                    && JawnHouseTls.shouldProceed(JawnWebViewActivity.this, error.getUrl(), error)) {
                handler.proceed();
            } else {
                handler.cancel();
            }
        }
    }
}
