package com.jawnos.app;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.util.Log;
import android.webkit.CookieManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The first native Manager screen on the phone: the Rust engine's Clock
 * (engine/crates/jawn-ui) presented into a SurfaceView through libjawn_ui.so.
 * The state comes from the existing /manager/clock/state route with the app's
 * own cookie and house trust. The WebUI remains the normal app; this activity
 * is its own exported screen for the slice-2 pilot.
 */
public class JawnNativeClockActivity extends Activity {

    private static final String TAG = "JawnNativeClock";

    private static final long STATE_INTERVAL_MS = 15000L;
    private static final long TICK_MS = 1000L;

    private SurfaceView surfaceView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService fetchPool = Executors.newSingleThreadExecutor();
    private boolean attached;
    private boolean resumed;
    private boolean fetching;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!attached || !resumed) return;
            int changed = JawnNativeUi.tick();
            if (changed > 0) JawnNativeUi.present();
            ui.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!attached || !resumed) return;
            requestState();
            ui.postDelayed(this, STATE_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        surfaceView = new SurfaceView(this);
        setContentView(surfaceView);
        hideSystemBars();
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                // surfaceChanged carries the size and attaches.
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (!holder.getSurface().isValid()) return;
                if (!attached) {
                    int ok = JawnNativeUi.attach(holder.getSurface(), width, height);
                    attached = ok == 1;
                    if (attached) {
                        JawnLog.append("native clock: attached " + width + "x" + height);
                        Log.i(TAG, "attached " + width + "x" + height);
                        requestState();
                        scheduleLoops();
                    } else {
                        JawnLog.append("native clock: attach failed: " + JawnNativeUi.error());
                        Log.w(TAG, "attach failed: " + JawnNativeUi.error());
                    }
                } else {
                    JawnNativeUi.resize(width, height);
                    JawnNativeUi.present();
                }
            }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                ui.removeCallbacks(tick);
                ui.removeCallbacks(refresh);
                if (attached) {
                    JawnNativeUi.detach();
                    attached = false;
                }
            }
        });
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (!attached) return false;
                int phase;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN: phase = 1; break;
                    case MotionEvent.ACTION_MOVE: phase = 0; break;
                    case MotionEvent.ACTION_UP: phase = 2; break;
                    default: return true;
                }
                int action = JawnNativeUi.pointer(
                    (int) event.getX(), (int) event.getY(), phase);
                if (action > 0) {
                    JawnLog.append("native clock: action=" + action + " refresh");
                    requestState();
                }
                return true;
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

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (attached) scheduleLoops();
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        fetchPool.shutdownNow();
        if (attached) {
            JawnNativeUi.detach();
            attached = false;
        }
        super.onDestroy();
    }

    private void scheduleLoops() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(refresh);
        ui.post(tick);
        ui.post(refresh);
    }

    private void requestState() {
        if (fetching) return;
        fetching = true;
        fetchPool.execute(new Runnable() {
            @Override public void run() {
                final String json = fetchClockState();
                ui.post(new Runnable() {
                    @Override public void run() {
                        fetching = false;
                        if (!attached) return;
                        if (json == null) {
                            JawnLog.append("native clock: state fetch returned nothing");
                            Log.w(TAG, "state fetch returned nothing");
                            return;
                        }
                        int stateOk = JawnNativeUi.setState(json);
                        Log.i(TAG, "setState=" + stateOk + " present=" + JawnNativeUi.present());
                        if (stateOk == 0) {
                            JawnLog.append("native clock: engine rejected state: "
                                + JawnNativeUi.error());
                        }
                        JawnNativeUi.present();
                    }
                });
            }
        });
    }

    private String fetchClockState() {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                int port = JawnLauncher.getJawnPort(this);
                String origin = "https://" + JawnLauncher.managerHost(this) + ":" + port;
                if (attempt > 0) clearPresidentCookie(origin);
                String cookie = JawnPhoneBridge.presidentCookie(this, origin, port);
                conn = (HttpURLConnection) new URL(origin + "/manager/clock/state").openConnection();
                JawnPhoneBridge.trustHouse(conn, this);
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("Accept", "application/json");
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
                int code = conn.getResponseCode();
                if ((code == 401 || code == 403) && attempt == 0) {
                    JawnLog.append("native clock: state answered " + code + ", reminting the session");
                    Log.i(TAG, "state answered " + code + ", reminting");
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
                JawnLog.append("native clock: state fetch failed: " + t);
                Log.w(TAG, "state fetch failed", t);
                return null;
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private void clearPresidentCookie(String origin) {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setCookie(origin + "/", "president=; Max-Age=0; path=/");
            cm.flush();
        } catch (Throwable ignored) { }
    }
}
