package com.jawnos.app;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The Android host for the Rust web engine's page view (A8): one SurfaceView
 * presenting jawn-web's frames through libjawn_web_android.so, with touch,
 * IME, lifecycle, the existing Java bridges, notifications, runtime
 * permissions, the file chooser, accessibility and hardware Back.
 *
 * It loads the house Manager page at the same origin the WebView uses (with
 * the app's own cookie and house trust), so the engine's route bridge and
 * jawnos.android calls reach the same server the WebUI does. The WebUI stays
 * the normal app; this activity is the A8 pilot screen.
 */
public class JawnNativeWebActivity extends Activity {

    private static final String TAG = "JawnNativeWeb";

    private SurfaceView surfaceView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService fetchPool = Executors.newSingleThreadExecutor();
    private boolean attached;
    private boolean contentMode;
    private boolean resumed;
    private boolean fetching;
    private String origin = "";

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!attached || !resumed) return;
            if (contentMode) {
                JawnWebEngine.contentPump();
                int step = JawnWebEngine.contentStep(System.currentTimeMillis());
                if (step == 1) {
                    JawnLog.append("native web: content crash: " + JawnWebEngine.error());
                    Log.w(TAG, "content crash: " + JawnWebEngine.error());
                } else if (step == 2) {
                    JawnLog.append("native web: content restarted " + JawnWebEngine.contentJson());
                }
                JawnWebEngine.contentPresent();
            } else {
                JawnWebEngine.present();
            }
            ui.postDelayed(this, 250L);
        }
    };

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!attached || !resumed) return;
            loadPage();
            ui.postDelayed(this, 30000L);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        surfaceView = new SurfaceView(this);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        setContentView(surfaceView);
        hideSystemBars();
        wireSurface();
    }

    private void wireSurface() {
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                // surfaceChanged carries the size and attaches.
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format,
                                                 int width, int height) {
                if (!holder.getSurface().isValid()) return;
                if (!attached) {
                    contentMode = useContentProcess();
                    int ok = contentMode
                        ? JawnWebEngine.contentAttach(holder.getSurface(), width, height)
                        : JawnWebEngine.attach(holder.getSurface(), width, height);
                    attached = ok == 1;
                    if (attached) {
                        String mode = contentMode ? " content" : "";
                        JawnLog.append("native web: attached" + mode + " " + width + "x" + height);
                        Log.i(TAG, "attached" + mode + " " + width + "x" + height);
                        if (!contentMode) {
                            installHosts();
                            applyDisplay();
                        }
                        loadPage();
                        scheduleLoops();
                    } else {
                        JawnLog.append("native web: attach failed: " + JawnWebEngine.error());
                        Log.w(TAG, "attach failed: " + JawnWebEngine.error());
                    }
                } else if (contentMode) {
                    JawnWebEngine.contentResize(width, height);
                    JawnWebEngine.contentPresent();
                } else {
                    JawnWebEngine.resize(width, height);
                    applyDisplay();
                    JawnWebEngine.present();
                }
            }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                ui.removeCallbacks(tick);
                ui.removeCallbacks(refresh);
                if (attached) {
                    if (contentMode) {
                        JawnWebEngine.contentDetach();
                    } else {
                        JawnWebEngine.detach();
                    }
                    attached = false;
                }
            }
        });

        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (!attached) return false;
                if (contentMode) {
                    int x = (int) event.getX();
                    int y = (int) event.getY();
                    int action = event.getActionMasked();
                    if (action == MotionEvent.ACTION_MOVE) {
                        JawnWebEngine.contentInput("pointer-move", x + "," + y);
                    } else if (action == MotionEvent.ACTION_DOWN) {
                        JawnWebEngine.contentInput("pointer-button", x + "," + y + ",left,true");
                    } else if (action == MotionEvent.ACTION_UP) {
                        JawnWebEngine.contentInput("pointer-button", x + "," + y + ",left,false");
                    }
                    return true;
                }
                int bits = JawnWebEngine.touch(event.getPointerId(event.getActionIndex()),
                    (int) event.getX(), (int) event.getY(), event.getActionMasked());
                if ((bits & 4) != 0) showSoftKeyboard();
                return true;
            }
        });
    }

    private void installHosts() {
        Map<String, Object> bridges = JawnWebBridges.build(this, this::runPageScript);
        JawnWebEngine.setBridge(new JawnWebBridgeHost(bridges));
        JawnWebEngine.setNotify(new JawnWebNotifyHost(this));
    }

    private void applyDisplay() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int[] size = JawnDisplayMetrics.fullSize(this);
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        JawnWebEngine.setDisplay(size[0], size[1], JawnWebIntent.densityE4(dm.density), rotation,
            0, 0, 0, 0);
    }

    private void loadPage() {
        if (fetching || !attached) return;
        fetching = true;
        fetchPool.execute(new Runnable() {
            @Override public void run() {
                final String html = fetchPage();
                ui.post(new Runnable() {
                    @Override public void run() {
                        fetching = false;
                        if (!attached || html == null) return;
                        if (contentMode) {
                            int loaded = JawnWebEngine.contentLoad(contentGuestProgram(),
                                origin + "/manager/", html, true);
                            JawnLog.append("native web: content load=" + loaded
                                + " " + JawnWebEngine.contentJson());
                            String engineError = JawnWebEngine.error();
                            if (engineError != null && !engineError.isEmpty()) {
                                JawnLog.append("native web: engine: " + engineError);
                            }
                            if (loaded == 0) {
                                JawnLog.append("native web: engine rejected page: " + engineError);
                            }
                            JawnWebEngine.contentPresent();
                            return;
                        }
                        int loaded = JawnWebEngine.loadHtml(html, origin, true);
                        JawnLog.append("native web: loadHtml=" + loaded);
                        String engineError = JawnWebEngine.error();
                        if (engineError != null && !engineError.isEmpty()) {
                            JawnLog.append("native web: engine: " + engineError);
                        }
                        if (loaded == 0) {
                            JawnLog.append("native web: engine rejected page: " + engineError);
                        }
                        JawnWebEngine.present();
                    }
                });
            }
        });
    }

    private String fetchPage() {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                int port = JawnLauncher.getJawnPort(this);
                String base = "https://" + JawnLauncher.managerHost(this) + ":" + port;
                origin = base;
                if (attempt > 0) clearPresidentCookie(base);
                String cookie = JawnPhoneBridge.presidentCookie(this, base, port, attempt > 0);
                conn = (HttpURLConnection) new URL(base + "/manager/").openConnection();
                JawnPhoneBridge.trustHouse(conn, this);
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Accept", "text/html");
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
                int code = conn.getResponseCode();
                if ((code == 401 || code == 403) && attempt == 0) {
                    JawnLog.append("native web: page answered " + code + ", reminting the session");
                    continue;
                }
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (in == null) return null;
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) buffer.write(chunk, 0, n);
                try { in.close(); } catch (Throwable ignored) { }
                if (code >= 400) return null;
                return buffer.toString("UTF-8");
            } catch (Throwable t) {
                JawnLog.append("native web: page fetch failed: " + t);
                Log.w(TAG, "page fetch failed", t);
                return null;
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private void clearPresidentCookie(String base) {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setCookie(base + "/", "president=; Max-Age=0; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/; Secure; HttpOnly");
            cm.flush();
        } catch (Throwable ignored) { }
    }

    /** Use the separate content process when the engine exports the A8.2 ABI
     *  and its staged guest binary sits beside this library; the launch
     *  intent's boolean `content_process` extra can force the choice. */
    private boolean useContentProcess() {
        if (!JawnWebEngine.contentAvailable()) return false;
        File guest = new File(contentGuestProgram());
        if (!guest.isFile()) {
            JawnLog.append("native web: content guest missing at " + guest);
            return false;
        }
        return getIntent() == null || !getIntent().hasExtra("content_process")
            || getIntent().getBooleanExtra("content_process", true);
    }

    private String contentGuestProgram() {
        return new File(getApplicationInfo().nativeLibraryDir, "libjawn_web_host.so")
            .getAbsolutePath();
    }

    private void scheduleLoops() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        ui.post(tick);
        ui.post(refresh);
    }

    private void showSoftKeyboard() {
        try {
            InputMethodManager imm =
                (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(surfaceView, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) { }
    }

    private void hideSoftKeyboard() {
        try {
            InputMethodManager imm =
                (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(surfaceView.getWindowToken(), 0);
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        JawnWebEngine.lifecycle(1);
        if (attached) scheduleLoops();
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        JawnWebEngine.lifecycle(0);
        super.onPause();
    }

    @Override
    protected void onStop() {
        JawnWebEngine.lifecycle(2);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        fetchPool.shutdownNow();
        JawnWebEngine.lifecycle(3);
        if (attached) {
            if (contentMode) {
                JawnWebEngine.contentDetach();
            } else {
                JawnWebEngine.detach();
            }
            attached = false;
        }
        super.onDestroy();
    }

    /** Apply one hardware Back press from the activity; returns true when the
     *  page claimed it or it only hid the soft keyboard. */
    public boolean applyBack() {
        int outcome = JawnWebEngine.back(surfaceView != null && surfaceView.hasFocus());
        if (JawnWebIntent.backShouldExit(outcome)) return false;
        if (JawnWebIntent.backHidKeyboard(outcome)) hideSoftKeyboard();
        return true;
    }

    private void runPageScript(String script) {
        // The bridges push their results back through a window function the
        // engine page defines; the native host has no WebView to evaluate it.
        // The page's own route write is its source of truth.
        Log.d(TAG, "bridge script: " + (script == null ? "" : script));
    }

    private void handlePresentation() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (attached) {
                    if (contentMode) JawnWebEngine.contentPresent();
                    else JawnWebEngine.present();
                }
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void hideSystemBars() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }
}
