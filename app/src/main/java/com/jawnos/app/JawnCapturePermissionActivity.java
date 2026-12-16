package com.jawnos.app;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

/**
 * The screen-capture consent trampoline for JawnScreenCapture.
 *
 * MediaProjection consent is an Activity flow (the system dialog must
 * be launched with startActivityForResult), so JawnScreenCapture starts
 * this translucent, title-less Activity (see the manifest entry,
 * modelled on JawnBridgeAuthActivity), which immediately re-launches
 * the system consent intent, forwards the answer to
 * JawnScreenCapture.onPermissionResult(), and finishes. It has no UI
 * of its own and is never meant to be seen.
 *
 * If the consent intent is unavailable or cannot be launched, the
 * answer forwarded is a cancellation, which JawnScreenCapture turns
 * into the pending callback's null. The pending callback itself lives
 * in JawnScreenCapture (static), not here, so it survives this
 * activity finishing; it does not survive process death.
 */
public class JawnCapturePermissionActivity extends Activity {

    private static final int REQUEST_SCREEN_CAPTURE = 7107;

    private boolean forwarded;

    /**
     * Open the consent trampoline from an activity. Returns false when
     * the activity is unusable or the launch failed, so the caller can
     * answer its pending callback with null instead of waiting forever.
     * NEW_TASK is set the way DeviceService launches
     * JawnBridgeAuthActivity, so the trampoline also works when the
     * caller is not at the top of its own task.
     */
    public static boolean launch(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        try {
            Intent intent = new Intent(activity, JawnCapturePermissionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            return true;
        } catch (Throwable t) {
            try { JawnLog.append("screen capture: could not open consent screen: " + t); }
            catch (Throwable ignored) { }
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent consent = null;
        try {
            MediaProjectionManager manager = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
            consent = manager == null ? null : manager.createScreenCaptureIntent();
        } catch (Throwable t) {
            try { JawnLog.append("screen capture: no consent intent: " + t); }
            catch (Throwable ignored) { }
        }
        if (consent == null) {
            forward(RESULT_CANCELED, null);
            return;
        }
        try {
            startActivityForResult(consent, REQUEST_SCREEN_CAPTURE);
        } catch (Throwable t) {
            try { JawnLog.append("screen capture: consent launch failed: " + t); }
            catch (Throwable ignored) { }
            forward(RESULT_CANCELED, null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SCREEN_CAPTURE) {
            forward(resultCode, data);
        } else {
            finish();
        }
    }

    private void forward(int resultCode, Intent data) {
        if (forwarded) { return; }
        forwarded = true;
        try {
            JawnScreenCapture.onPermissionResult(resultCode, data);
        } catch (Throwable t) {
            try { JawnLog.append("screen capture: consent forwarding failed: " + t); }
            catch (Throwable ignored) { }
        }
        finish();
    }
}
