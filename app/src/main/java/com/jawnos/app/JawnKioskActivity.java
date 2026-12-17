package com.jawnos.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.jawnos.shared.logger.Logger;

/**
 * The appliance face the house holds a device on.
 *
 * Started by DeviceService's {@code device.owner_lock_task} verb, and only
 * after that verb has confirmed this app is the device owner. It enters lock
 * task itself, so the lock is the platform's and this activity is not the gate.
 *
 * The escape path is the house's: the same verb with {@code enter:false} (or
 * {@code device.owner_remove}) releases the task, and adb can always release a
 * device owner. While the house's lock task is actually held, Back shows that
 * path instead of silently finishing the face; when the device is not the
 * owner (or the platform only pinned the screen), Back and the system's own
 * unpin gesture still leave, so a mislaunched kiosk never traps a person.
 */
public class JawnKioskActivity extends Activity {

    public static final String EXTRA_ENTER = "enter";

    private static final String LOG_TAG = "JawnKioskActivity";

    private TextView state;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildFace());
        apply(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        apply(intent);
    }

    @Override
    protected void onDestroy() {
        stopLockTaskQuietly();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (lockTaskState() == ActivityManager.LOCK_TASK_MODE_LOCKED) {
            Toast.makeText(this, "The house holds this screen; it releases it, not this face",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        // Pinned by the platform only, or not locked at all: leaving is the
        // person's call.
        stopLockTaskQuietly();
        super.onBackPressed();
    }

    /** Enter or release according to the flag the house sent. */
    private void apply(Intent intent) {
        boolean enter = intent != null && intent.getBooleanExtra(EXTRA_ENTER, false);
        if (!enter) {
            stopLockTaskQuietly();
            finish();
            return;
        }
        boolean started = startLockTaskQuietly();
        if (state != null) {
            state.setText(started
                    ? "Kiosk mode is on."
                    : "Kiosk mode was refused; the device owner is not in place.");
        }
    }

    private boolean startLockTaskQuietly() {
        try {
            startLockTask();
            Logger.logInfo(LOG_TAG, "lock task entered");
            return true;
        } catch (Throwable t) {
            Logger.logInfo(LOG_TAG, "lock task entry refused: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private void stopLockTaskQuietly() {
        try {
            if (lockTaskState() == ActivityManager.LOCK_TASK_MODE_NONE) return;
            stopLockTask();
            Logger.logInfo(LOG_TAG, "lock task released");
        } catch (Throwable t) {
            Logger.logInfo(LOG_TAG, "lock task release refused: " + t.getClass().getSimpleName());
        }
    }

    private int lockTaskState() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            return am == null ? ActivityManager.LOCK_TASK_MODE_NONE : am.getLockTaskModeState();
        } catch (Throwable t) {
            return ActivityManager.LOCK_TASK_MODE_NONE;
        }
    }

    private View buildFace() {
        LinearLayout face = new LinearLayout(this);
        face.setOrientation(LinearLayout.VERTICAL);
        face.setGravity(Gravity.CENTER);
        face.setBackgroundColor(Color.BLACK);
        face.setPadding(dp(32), dp(32), dp(32), dp(32));

        TextView title = new TextView(this);
        title.setText("JawnOS");
        title.setTextColor(0xFFFFCC00);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        title.setGravity(Gravity.CENTER);
        face.addView(title);

        state = new TextView(this);
        state.setTextColor(0xFFEDEDED);
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        state.setGravity(Gravity.CENTER);
        state.setPadding(0, dp(16), 0, dp(16));
        face.addView(state);

        TextView hint = new TextView(this);
        hint.setText("This screen is held by the house. There is no exit gesture here while "
                + "the lock task is held: the house releases it through device.owner_lock_task "
                + "with enter:false.");
        hint.setTextColor(0xFF8E8E8E);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hint.setGravity(Gravity.CENTER);
        face.addView(hint);

        return face;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
