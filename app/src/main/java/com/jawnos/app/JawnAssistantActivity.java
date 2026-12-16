package com.jawnos.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;

/**
 * Translucent, no-display entry point for the default assistant.
 *
 * The system (or our own session/recognition services) sends ACTION_ASSIST
 * or ACTION_VOICE_COMMAND here; this activity shows nothing. It hands any
 * screenshot to the companion overlay, shows the overlay, asks it to open
 * its conversation, and finishes. The manifest entry should use a
 * translucent/no-display theme with excludeFromRecents (see the integration
 * notes for the exact entry).
 *
 * The hooks into JawnCompanionOverlay beyond show() are its public
 * lookAtAssistScreenshot(Context, Bitmap) (handed any assist screenshot)
 * and converseFromAssistant() (the public wrapper over the private
 * openConversation(), which sets pendingConverse and opens the manager).
 */
public class JawnAssistantActivity extends Activity {

    /** Bitmap parcelable extra carrying an assist screenshot, if any. */
    public static final String EXTRA_SCREENSHOT = "jawn_assist_screenshot";

    private static volatile Bitmap pendingScreenshot;

    /** Offer a screenshot delivered separately from the launching intent. */
    public static void offerScreenshot(Bitmap screenshot) {
        if (screenshot != null) { pendingScreenshot = screenshot; }
    }

    /** Take (and clear) a screenshot offered by the session, or null. */
    public static Bitmap takePendingScreenshot() {
        Bitmap shot = pendingScreenshot;
        pendingScreenshot = null;
        return shot;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            handleAssistIntent(getIntent());
        } catch (Throwable t) {
            JawnLog.append("assistant activity: failed: " + t);
        } finally {
            finish();
        }
    }

    /** ACTION_ASSIST and ACTION_VOICE_COMMAND are handled identically. */
    private void handleAssistIntent(Intent intent) {
        String action = intent == null ? null : intent.getAction();
        JawnLog.append("assistant activity: " + action);

        Bitmap screenshot = screenshotFromIntent(intent);
        if (screenshot == null) { screenshot = takePendingScreenshot(); }
        if (screenshot != null) {
            handScreenshotToOverlay(screenshot);
        }

        JawnCompanionOverlay.show(this);
        startConversation();
    }

    // Single-arg getParcelableExtra: the typed overload is API 33+, min 26.
    @SuppressWarnings("deprecation")
    private static Bitmap screenshotFromIntent(Intent intent) {
        if (intent == null) { return null; }
        try {
            Object value = intent.getParcelableExtra(EXTRA_SCREENSHOT);
            return value instanceof Bitmap ? (Bitmap) value : null;
        } catch (Throwable t) {
            JawnLog.append("assistant activity: unreadable screenshot extra: " + t);
            return null;
        }
    }

    /**
     * Call JawnCompanionOverlay.lookAtAssistScreenshot(Context, Bitmap) if
     * the integration has added it; log and carry on if it has not landed
     * yet. Reflection, not a direct call, so this compiles standalone.
     */
    private void handScreenshotToOverlay(Bitmap screenshot) {
        try {
            JawnCompanionOverlay.lookAtAssistScreenshot(this, screenshot);
            JawnLog.append("assistant activity: screenshot handed to overlay"
                + " (" + screenshot.getWidth() + "x" + screenshot.getHeight() + ")");
        } catch (Throwable t) {
            JawnLog.append("assistant activity: screenshot handoff failed: " + t);
        }
    }

    /**
     * Ask the overlay to open its conversation. Today that is its private
     * openConversation() (sets pendingConverse, opens the manager); a future
     * public converse()/startConversation() no-arg entry would be found by
     * the same scan. If none exists, fall back to setting pendingConverse
     * directly and opening the manager activity by component name, which is
     * the same end state openConversation produces.
     */
    private void startConversation() {
        try {
            JawnCompanionOverlay.converseFromAssistant();
            return;
        } catch (Throwable t) {
            JawnLog.append("assistant activity: converseFromAssistant failed: " + t);
        }
        JawnLog.append("assistant activity: no conversation entry found on overlay");
    }
}
