package com.jawnos.app;

import android.app.Activity;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.jawnos.R;

/**
 * The house's second surface, launched onto one display by
 * {@link JawnDisplays#present(Context, int)} with
 * ActivityOptions.setLaunchDisplayId() - a USB-C/HDMI monitor, a dock, or a
 * tablet's external screen.
 *
 * It draws the same local clock, brand and widget status as the dream, in the
 * dream's own layout, and never opens a WebView: the second display is a
 * status surface, not a second manager. It finishes when its display is
 * unplugged, and a tap dismisses it.
 */
public class JawnDisplayActivity extends Activity {

    public static final String EXTRA_DISPLAY_ID = "com.jawnos.app.EXTRA_DISPLAY_ID";

    private static final long MINUTE_MS = 60L * 1000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView clock;
    private TextView date;
    private TextView status;
    private TextView footer;
    private DisplayManager manager;
    private DisplayManager.DisplayListener listener;
    private boolean listening;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            ui.postDelayed(this, MINUTE_MS - (System.currentTimeMillis() % MINUTE_MS) + 100L);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setContentView(R.layout.jawn_dream);
        clock = findViewById(R.id.jawn_dream_clock);
        date = findViewById(R.id.jawn_dream_date);
        status = findViewById(R.id.jawn_dream_status);
        footer = findViewById(R.id.jawn_dream_footer);

        View root = findViewById(R.id.jawn_dream_root);
        if (root != null) {
            root.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { finish(); }
            });
        }
        listenForDisplayChanges();
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(tick);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        if (listening && manager != null && listener != null) {
            try { manager.unregisterDisplayListener(listener); } catch (Throwable ignored) { }
        }
        listening = false;
        super.onDestroy();
    }

    /**
     * The display is the only thing that can end this surface on its own: a
     * pulled cable removes it, and the activity must not linger on another
     * display. A change re-reads the size and refresh rate.
     */
    private void listenForDisplayChanges() {
        manager = JawnDisplays.manager(this);
        if (manager == null) return;
        listener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int displayId) { }
            @Override public void onDisplayRemoved(int displayId) {
                if (displayId == currentDisplayId()) finish();
            }
            @Override public void onDisplayChanged(int displayId) {
                if (displayId == currentDisplayId()) refresh();
            }
        };
        try {
            manager.registerDisplayListener(listener, ui);
            listening = true;
        } catch (Throwable ignored) {
            listener = null;
        }
    }

    private Display currentDisplay() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Display own = getDisplay();
                if (own != null) return own;
            }
            return getWindowManager().getDefaultDisplay();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private int currentDisplayId() {
        Display display = currentDisplay();
        return display == null ? Display.INVALID_DISPLAY : display.getDisplayId();
    }

    private void refresh() {
        long now = System.currentTimeMillis();
        if (clock != null) clock.setText(JawnDreamService.clockText(this, now));
        if (date != null) date.setText(JawnDreamService.dateText(now));
        if (status != null) {
            String line = JawnDreamService.widgetStatus(this);
            status.setText(line);
            status.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (footer != null) footer.setText(footerText());
    }

    private String footerText() {
        String text = getString(R.string.jawn_display_dismiss);
        Display display = currentDisplay();
        if (display == null) return text;
        return text + "  ·  " + display.getDisplayId()
            + "  ·  " + display.getWidth() + "x" + display.getHeight()
            + "  ·  " + Math.round(display.getRefreshRate()) + " Hz";
    }
}
