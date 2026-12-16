package com.jawnos.app;

import android.app.assist.AssistContent;
import android.app.assist.AssistStructure;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;

import java.util.Set;

/**
 * One assistant invocation. There is no session window to draw: showing the
 * session launches JawnAssistantActivity, which brings up the companion
 * overlay and its conversation, and the session then hides itself.
 *
 * A screenshot, when the system supplies one (SHOW_WITH_SCREENSHOT), may
 * arrive through onHandleScreenshot or, on some builds, inside a Bundle.
 * Both paths are handled defensively: a Bitmap found in a Bundle is passed
 * to the activity under JawnAssistantActivity.EXTRA_SCREENSHOT, and one
 * delivered separately is offered to it through its pending-screenshot
 * holder, so the activity can hand it to the overlay either way.
 *
 * Note there is no onAssist(Bundle) in the SDK: assist data arrives through
 * onHandleAssist(Bundle, AssistStructure, AssistContent) (or the AssistState
 * overload). Verified against android-36.
 */
public class JawnAssistantSession extends VoiceInteractionSession {

    /** Brief wait for onHandleScreenshot when a screenshot was promised. */
    private static final long SCREENSHOT_GRACE_MS = 350L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Bitmap screenshot;
    private boolean shown;
    private boolean launched;

    public JawnAssistantSession(Context context) {
        super(context);
    }

    @Override
    public void onShow(Bundle args, int showFlags) {
        super.onShow(args, showFlags);
        // The system can reuse one session object for later invocations
        // (no new onNewSession): every show is a fresh invocation, so the
        // one-launch guard and any stale screenshot from the last one reset.
        shown = true;
        launched = false;
        screenshot = null;
        main.removeCallbacksAndMessages(null);
        JawnLog.append("assistant session: show flags=" + showFlags
            + " args=" + describeKeys(args));
        Bitmap fromArgs = bitmapFromBundle(args, "onShow args");
        if (fromArgs != null) { screenshot = fromArgs; }

        if (screenshot != null
            || (showFlags & SHOW_WITH_SCREENSHOT) == 0) {
            launchAssistant();
        } else {
            // A screenshot was asked for but has not landed yet; give
            // onHandleScreenshot a short grace period, then launch anyway
            // so the user is never left waiting on a picture.
            main.postDelayed(new Runnable() {
                @Override public void run() { launchAssistant(); }
            }, SCREENSHOT_GRACE_MS);
        }
    }

    // The 3-arg overload is deprecated in SDK 36 for the AssistState
    // overload (newer API than minSdk 26), but is still delivered.
    @SuppressWarnings("deprecation")
    @Override
    public void onHandleAssist(Bundle data, AssistStructure structure,
                               AssistContent content) {
        super.onHandleAssist(data, structure, content);
        JawnLog.append("assistant session: handleAssist data=" + describeKeys(data)
            + " structure=" + (structure != null)
            + " content=" + (content != null));
        Bitmap fromData = bitmapFromBundle(data, "onHandleAssist data");
        if (fromData != null) { screenshot = fromData; }
    }

    @Override
    public void onHandleScreenshot(Bitmap shot) {
        super.onHandleScreenshot(shot);
        JawnLog.append("assistant session: screenshot "
            + (shot == null ? "null" : shot.getWidth() + "x" + shot.getHeight()));
        if (shot != null) { screenshot = shot; }
        if (shown) { launchAssistant(); }
    }

    @Override
    public void onHide() {
        JawnLog.append("assistant session: hide");
        shown = false;
        launched = false;
        main.removeCallbacksAndMessages(null);
        super.onHide();
    }

    @Override
    public void onDestroy() {
        JawnLog.append("assistant session: destroy");
        launched = true;
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /** Launch the activity once, then hide this (windowless) session. */
    private void launchAssistant() {
        if (launched) { return; }
        launched = true;

        if (screenshot != null) {
            JawnAssistantActivity.offerScreenshot(screenshot);
        }
        Intent intent = new Intent(getContext(), JawnAssistantActivity.class);
        intent.setAction(Intent.ACTION_ASSIST);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        /* No screenshot extra on the intent: a full-screen bitmap is
           ~10 MB raw and the activity-launch binder transaction caps at
           ~1 MB (TransactionTooLargeException would lose the launch).
           The static pending-screenshot holder above carries it instead. */
        try {
            // The session's own door: grants the assist activity launch the
            // system expects from a background voice-interaction session.
            startVoiceActivity(intent);
            JawnLog.append("assistant session: launched JawnAssistantActivity"
                + (screenshot != null ? " with screenshot" : ""));
        } catch (Throwable t) {
            try {
                getContext().startActivity(intent);
                JawnLog.append("assistant session: launched JawnAssistantActivity"
                    + (screenshot != null ? " with screenshot" : ""));
            } catch (Throwable t2) {
                JawnLog.append("assistant session: could not launch activity: " + t2);
            }
        }
        // The activity owns the screen now; this session draws nothing.
        hide();
    }

    /**
     * Defensive scan for a Bitmap parcelable: checks every key rather than
     * trusting one name, and logs the keys seen (names only, never values).
     */
    private static Bitmap bitmapFromBundle(Bundle bundle, String where) {
        if (bundle == null) { return null; }
        Set<String> keys;
        try {
            keys = bundle.keySet();
        } catch (Throwable t) {
            keys = null;
        }
        if (keys == null) { return null; }
        for (String key : keys) {
            try {
                Object value = bundle.get(key);
                if (value instanceof Bitmap) {
                    JawnLog.append("assistant session: Bitmap in " + where
                        + " under key \"" + key + "\"");
                    return (Bitmap) value;
                }
            } catch (Throwable ignored) {
                // Not a parcelable we can read here; keep scanning.
            }
        }
        return null;
    }

    private static String describeKeys(Bundle bundle) {
        if (bundle == null) { return "null"; }
        try {
            return String.valueOf(bundle.keySet());
        } catch (Throwable t) {
            return "(unreadable)";
        }
    }
}
