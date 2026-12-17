package com.jawnos.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

/**
 * The playback-capture consent trampoline.
 *
 * MediaProjection consent is an Activity flow, so JawnPlaybackCapture starts
 * this translucent, title-less Activity (the manifest entry mirrors
 * JawnCapturePermissionActivity), which immediately re-launches the system
 * consent intent and forwards the answer - the token's result code and Intent
 * - to {@link JawnPlaybackCapture}. It has no UI of its own and is never meant
 * to be seen.
 *
 * The bridge asks from DeviceService, not from a visible page, so the launch
 * uses NEW_TASK. If the consent intent is unavailable or cannot be launched,
 * the forwarded answer is a cancellation and the bridge reports
 * {@code consent_required} rather than waiting.
 */
public class JawnPlaybackCaptureActivity extends Activity {

    private static final int REQUEST_PLAYBACK_CAPTURE = 7108;

    private boolean forwarded;

    /**
     * Open the consent trampoline. Returns false when the launch failed, so
     * the caller can clear its pending state instead of waiting forever.
     */
    public static boolean start(Context context) {
        if (context == null) { return false; }
        try {
            Intent intent = new Intent(context, JawnPlaybackCaptureActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            try { JawnLog.append("playback capture: could not open consent screen: " + t); }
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
            try { JawnLog.append("playback capture: no consent intent: " + t); }
            catch (Throwable ignored) { }
        }
        if (consent == null) {
            forward(RESULT_CANCELED, null);
            return;
        }
        try {
            startActivityForResult(consent, REQUEST_PLAYBACK_CAPTURE);
        } catch (Throwable t) {
            try { JawnLog.append("playback capture: consent launch failed: " + t); }
            catch (Throwable ignored) { }
            forward(RESULT_CANCELED, null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PLAYBACK_CAPTURE) {
            forward(resultCode, data);
        } else {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (!forwarded && !isChangingConfigurations()) {
            JawnPlaybackCapture.onConsentAbandoned();
        }
        super.onDestroy();
    }

    private void forward(int resultCode, Intent data) {
        if (forwarded) { return; }
        forwarded = true;
        try {
            JawnPlaybackCapture.onConsentResult(resultCode, data, getApplicationContext());
        } catch (Throwable t) {
            try { JawnLog.append("playback capture: consent forwarding failed: " + t); }
            catch (Throwable ignored) { }
        }
        finish();
    }
}
