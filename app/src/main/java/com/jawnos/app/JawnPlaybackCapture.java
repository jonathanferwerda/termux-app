package com.jawnos.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Audio playback capture: what this phone is playing (media and games), read
 * through the platform's own MediaProjection consent rather than a microphone.
 *
 * The consent is the same {@code createScreenCaptureIntent()} the screen
 * capture uses, but it is asked by {@link JawnPlaybackCaptureActivity} and the
 * result is kept here, because {@link JawnScreenCapture} consumes its
 * projection for one frame and never exposes a token. On Android 14+ the
 * {@code mediaProjection} foreground service ({@link JawnCaptureService}) is
 * started the moment consent arrives and kept while the projection is cached;
 * the notification says this phone is being listened to, not looked at.
 *
 * A granted projection is reused for {@link #SESSION_IDLE_MS} after the last
 * capture and then released (and the service stopped) on its own, so a
 * single consent does not leave a listening window open forever. The system's
 * projection callback drops the cache at once when the grant is revoked.
 *
 * Privacy limits, which the platform enforces rather than this class:
 * - A source app can opt out (its own capture policy / allow-capture-by-none),
 *   and its audio is then simply absent from the mix.
 * - DRM-protected or otherwise protected audio is not captured.
 * - Only {@code USAGE_MEDIA}, {@code USAGE_GAME} and {@code USAGE_UNKNOWN} are
 *   matched. Voice communication is never matched, so a call is not recorded.
 * - Playback capture needs Android 10 (API 29) and {@code RECORD_AUDIO}; older
 *   devices get {@code error:"unsupported"} and never a crash.
 *
 * Nothing here logs samples or file contents: the log sees consent state and
 * failures only, and the bridge reports levels, not audio.
 */
public final class JawnPlaybackCapture {

    public static final int SAMPLE_RATE = 16000;
    public static final int MIN_DURATION_MS = 100;
    public static final int MAX_DURATION_MS = 5000;
    public static final int DEFAULT_DURATION_MS = 250;

    /** How long a granted projection stays reusable after the last capture. */
    static final long SESSION_IDLE_MS = 120000L;

    /** A consent request with no answer this long may be asked again: a
     *  background activity launch can be silently deferred, and a stuck
     *  pending flag would otherwise block every later capture. */
    static final long CONSENT_WAIT_MS = 60000L;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /* Cached grant, guarded by LOCK. */
    private static MediaProjection projection;
    private static MediaProjection.Callback projectionCallback;
    private static Context appContext;
    private static boolean consentPending;
    private static long consentRequestedAt;
    private static long grantedAt;
    private static long lastUsedAt;
    private static String lastError = "";

    private JawnPlaybackCapture() {
    }

    /**
     * Record {@code duration_ms} (default 250, clamped to 100..5000) of the
     * phone's own media/game mix at 16 kHz mono PCM16, compute RMS and peak
     * dBFS, and optionally write a WAV to {@code out}. Blocking: call it off
     * the main thread (the device bridge already does).
     *
     * The answer is one object with either {@code ok:true} and the levels, or
     * {@code ok:false} and one of {@code permission_denied},
     * {@code consent_required} or {@code unsupported} (plus
     * {@code no_audio}, {@code audio_init_failed}, {@code audio_error} for a
     * real capture failure).
     */
    public static JSONObject capture(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        int duration = clampDuration(args == null
                ? DEFAULT_DURATION_MS : args.optInt("duration_ms", DEFAULT_DURATION_MS));
        String path = args == null ? "" : args.optString("out", "").trim();
        try {
            if (Build.VERSION.SDK_INT < 29) {
                return failure(out, "unsupported",
                        "playback capture needs Android 10 (API 29)");
            }
            if (context == null) {
                return failure(out, "unsupported", "no context");
            }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                out.put("ok", false);
                out.put("error", "permission_denied");
                out.put("permission", Manifest.permission.RECORD_AUDIO);
                out.put("message", "allow RECORD_AUDIO to hear this phone's media");
                return out;
            }

            MediaProjection active = currentProjection();
            if (active == null) {
                boolean requested = requestConsent(context);
                out.put("ok", false);
                out.put("error", "consent_required");
                out.put("consent_requested", requested);
                out.put("consent_pending", isConsentPending());
                out.put("message", "approve the capture consent dialog, then ask again");
                return out;
            }

            if (Build.VERSION.SDK_INT >= 34 && !JawnCaptureService.isForeground()) {
                if (!JawnCaptureService.start(context, true)
                        || !JawnCaptureService.awaitReady(4000L)) {
                    JawnCaptureService.stopPlayback();
                    clearProjection();
                    return failure(out, "consent_required",
                            "the mediaProjection foreground service is not running; ask again");
                }
            }

            return record(active, duration, path, out);
        } catch (SecurityException e) {
            clearProjection();
            JawnCaptureService.stopPlayback();
            return failure(out, "consent_required",
                    "the projection was revoked; ask again");
        } catch (Throwable t) {
            return failure(out, "audio_error", String.valueOf(t.getMessage()));
        }
    }

    /**
     * The bridge's read-only view: whether the platform, the microphone grant,
     * and a consent are in place, and how long the cached grant has left.
     */
    public static JSONObject status(Context context) {
        JSONObject out = new JSONObject();
        try {
            MediaProjection live = currentProjection();
            boolean permission = context != null
                    && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
            synchronized (LOCK) {
                long now = SystemClock.elapsedRealtime();
                out.put("available", Build.VERSION.SDK_INT >= 29);
                out.put("permission", permission);
                out.put("consent_granted", live != null);
                out.put("consent_pending", consentPending
                    && now - consentRequestedAt < CONSENT_WAIT_MS);
                if (live != null) {
                    out.put("granted_ms_ago", now - grantedAt);
                    out.put("idle_ms", now - lastUsedAt);
                }
                out.put("session_idle_ms", SESSION_IDLE_MS);
                out.put("last_error", lastError);
                out.put("usages", usageNames());
                out.put("limits", "voice communication is never matched; a source app may "
                        + "opt out, and DRM/protected audio is not captured");
            }
        } catch (Throwable t) {
            try {
                out.put("available", Build.VERSION.SDK_INT >= 29);
                out.put("last_error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** 100..5000 ms, the same clamp the verb promises. */
    public static int clampDuration(int requested) {
        return Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, requested));
    }

    /** Consent result, forwarded by {@link JawnPlaybackCaptureActivity}. */
    static void onConsentResult(int resultCode, Intent data, Context context) {
        boolean granted = resultCode == Activity.RESULT_OK && data != null;
        if (!granted) {
            synchronized (LOCK) {
                consentPending = false;
                lastError = "consent denied or cancelled";
            }
            JawnLog.append("playback capture: consent denied or cancelled");
            return;
        }
        Context app = context == null ? null : context.getApplicationContext();
        if (app == null) {
            synchronized (LOCK) {
                consentPending = false;
                lastError = "consent arrived without a context";
            }
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            synchronized (LOCK) {
                consentPending = false;
                lastError = "playback capture needs Android 10 (API 29)";
            }
            return;
        }
        synchronized (LOCK) {
            appContext = app;
            consentPending = true;
        }
        startGrant(app, resultCode, data);
    }

    /** The consent activity went away without an answer (process/back). */
    static void onConsentAbandoned() {
        synchronized (LOCK) {
            if (!consentPending) { return; }
            consentPending = false;
            lastError = "consent was abandoned";
        }
        JawnLog.append("playback capture: consent abandoned");
    }

    // ------------------------------------------------------------- recording

    private static JSONObject record(MediaProjection active, int duration, String path,
                                     JSONObject out) throws Exception {
        AudioRecord recorder = null;
        short[] pcm = new short[SAMPLE_RATE * duration / 1000];
        int stored = 0;
        long samples = 0;
        double sumSquares = 0;
        int peak = 0;
        long startedAt = 0;
        try {
            AudioPlaybackCaptureConfiguration config =
                new AudioPlaybackCaptureConfiguration.Builder(active)
                    // Never voice communication: a call is not a stream.
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            int minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) {
                return failure(out, "unsupported", "the device has no capture input");
            }
            int bufferBytes = Math.max(minBuffer, SAMPLE_RATE * 2 * duration / 1000);
            recorder = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                return failure(out, "audio_init_failed",
                        "the playback capture record could not start");
            }
            recorder.startRecording();
            startedAt = SystemClock.elapsedRealtime();
            short[] chunk = new short[1024];
            long endAt = startedAt + duration;
            while (SystemClock.elapsedRealtime() < endAt) {
                int n = recorder.read(chunk, 0, chunk.length);
                if (n < 0) { break; }
                for (int i = 0; i < n; i++) {
                    int v = chunk[i];
                    sumSquares += (double) v * (double) v;
                    int abs = v < 0 ? -v : v;
                    if (abs > peak) { peak = abs; }
                    if (stored < pcm.length) { pcm[stored++] = (short) v; }
                    samples++;
                }
            }
            if (samples <= 0) {
                out.put("ok", false);
                out.put("error", "no_audio");
                out.put("message", "nothing was capturable: the app may opt out, "
                        + "or the audio is DRM-protected or a call");
                return out;
            }

            double rms = Math.sqrt(sumSquares / samples);
            double rmsDbfs = rms <= 1.0 ? -120.0 : 20.0 * Math.log10(rms / 32768.0);
            double peakDbfs = peak <= 0 ? -120.0 : 20.0 * Math.log10(peak / 32768.0);
            out.put("ok", true);
            out.put("rms_dbfs", rounded(Math.max(-120.0, Math.min(0.0, rmsDbfs))));
            out.put("peak_dbfs", rounded(Math.max(-120.0, Math.min(0.0, peakDbfs))));
            out.put("duration_ms", duration);
            out.put("elapsed_ms", SystemClock.elapsedRealtime() - startedAt);
            out.put("samples", samples);
            out.put("sample_rate", SAMPLE_RATE);
            out.put("channels", 1);
            out.put("usages", usageNames());

            if (!path.isEmpty()) {
                File target = new File(path);
                if (writeWav(target, pcm, stored)) {
                    out.put("out", target.getAbsolutePath());
                } else {
                    out.put("out_error", "could not write the wav");
                }
            }
            synchronized (LOCK) {
                lastUsedAt = SystemClock.elapsedRealtime();
            }
            MAIN.removeCallbacks(IDLE_RELEASE);
            MAIN.postDelayed(IDLE_RELEASE, SESSION_IDLE_MS);
            return out;
        } finally {
            if (recorder != null) {
                try { recorder.stop(); } catch (Throwable ignored) { }
                try { recorder.release(); } catch (Throwable ignored) { }
            }
        }
    }

    /** RIFF/WAVE, PCM16 mono at {@link #SAMPLE_RATE}; written via a .part + rename. */
    private static boolean writeWav(File target, short[] pcm, int count) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) { return false; }
        File temp = new File(target.getPath() + ".part");
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            int dataBytes = count * 2;
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
            header.putInt(36 + dataBytes);
            header.put("WAVE".getBytes(StandardCharsets.US_ASCII));
            header.put("fmt ".getBytes(StandardCharsets.US_ASCII));
            header.putInt(16);
            header.putShort((short) 1);
            header.putShort((short) 1);
            header.putInt(SAMPLE_RATE);
            header.putInt(SAMPLE_RATE * 2);
            header.putShort((short) 2);
            header.putShort((short) 16);
            header.put("data".getBytes(StandardCharsets.US_ASCII));
            header.putInt(dataBytes);
            stream.write(header.array());
            ByteBuffer body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                body.putShort(pcm[i]);
            }
            stream.write(body.array());
            stream.flush();
        } catch (Throwable t) {
            temp.delete();
            return false;
        }
        if (!temp.renameTo(target)) {
            target.delete();
            if (!temp.renameTo(target)) {
                temp.delete();
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------- consent

    /**
     * The cached grant, dropping it when it has been idle too long. The
     * release itself happens outside the lock, so no callback runs under it.
     */
    private static MediaProjection currentProjection() {
        MediaProjection expired = null;
        MediaProjection.Callback expiredCallback = null;
        MediaProjection live;
        synchronized (LOCK) {
            if (projection != null
                    && SystemClock.elapsedRealtime() - lastUsedAt > SESSION_IDLE_MS) {
                expired = projection;
                expiredCallback = projectionCallback;
                projection = null;
                projectionCallback = null;
            }
            live = projection;
        }
        if (expired != null) {
            stopProjection(expired, expiredCallback);
            JawnCaptureService.stopPlayback();
            JawnLog.append("playback capture: consent idle; released");
        }
        return live;
    }

    private static boolean isConsentPending() {
        synchronized (LOCK) {
            return consentPending
                && SystemClock.elapsedRealtime() - consentRequestedAt < CONSENT_WAIT_MS;
        }
    }

    /** Ask the translucent activity for consent, once at a time. */
    private static boolean requestConsent(Context context) {
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (consentPending && now - consentRequestedAt < CONSENT_WAIT_MS) {
                return false;
            }
            consentPending = true;
            consentRequestedAt = now;
            appContext = context.getApplicationContext();
        }
        if (!JawnPlaybackCaptureActivity.start(context)) {
            synchronized (LOCK) {
                consentPending = false;
                lastError = "the consent screen could not open";
            }
            JawnLog.append("playback capture: consent screen could not open");
            return false;
        }
        return true;
    }

    /* Start the mediaProjection FGS before touching the grant (API 34+),
       then create and cache the projection on the main thread. */
    private static void startGrant(final Context context, final int resultCode,
                                   final Intent data) {
        if (Build.VERSION.SDK_INT >= 34) {
            if (!JawnCaptureService.start(context, true)) {
                failConsent("the mediaProjection foreground service could not start");
                return;
            }
            Thread waiter = new Thread(new Runnable() {
                @Override public void run() {
                    final boolean ready = JawnCaptureService.awaitReady(4000L);
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (!ready) {
                                JawnCaptureService.stopPlayback();
                                failConsent("the mediaProjection foreground service never "
                                        + "became foreground");
                                return;
                            }
                            completeGrant(resultCode, data, context);
                        }
                    });
                }
            }, "JawnPlaybackFgsWait");
            waiter.start();
            return;
        }
        completeGrant(resultCode, data, context);
    }

    private static void completeGrant(int resultCode, Intent data, Context context) {
        MediaProjection granted = null;
        MediaProjection.Callback callback = null;
        try {
            MediaProjectionManager manager = (MediaProjectionManager)
                context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                throw new IllegalStateException("no projection manager");
            }
            granted = manager.getMediaProjection(resultCode, data);
            if (granted == null) {
                throw new IllegalStateException("no projection granted");
            }
            callback = new MediaProjection.Callback() {
                @Override public void onStop() {
                    handleProjectionStop(this);
                }
            };
            granted.registerCallback(callback, MAIN);
        } catch (Throwable t) {
            if (granted != null) {
                try { granted.stop(); } catch (Throwable ignored) { }
            }
            JawnCaptureService.stopPlayback();
            failConsent("the consent result was unusable: " + t.getMessage());
            return;
        }
        synchronized (LOCK) {
            projection = granted;
            projectionCallback = callback;
            grantedAt = SystemClock.elapsedRealtime();
            lastUsedAt = grantedAt;
            consentPending = false;
            lastError = "";
        }
        MAIN.removeCallbacks(IDLE_RELEASE);
        MAIN.postDelayed(IDLE_RELEASE, SESSION_IDLE_MS);
        JawnLog.append("playback capture: consent granted");
    }

    private static void failConsent(String reason) {
        synchronized (LOCK) {
            consentPending = false;
            lastError = reason;
        }
        JawnLog.append("playback capture: " + reason);
    }

    private static void handleProjectionStop(MediaProjection.Callback self) {
        MediaProjection stopped;
        MediaProjection.Callback callback;
        synchronized (LOCK) {
            if (projectionCallback != self) { return; }
            stopped = projection;
            callback = projectionCallback;
            projection = null;
            projectionCallback = null;
            consentPending = false;
        }
        MAIN.removeCallbacks(IDLE_RELEASE);
        if (stopped != null && callback != null) {
            try { stopped.unregisterCallback(callback); } catch (Throwable ignored) { }
        }
        JawnCaptureService.stopPlayback();
        JawnLog.append("playback capture: projection stopped");
    }

    /** Drop the cached grant (a revoked or unusable token). */
    private static void clearProjection() {
        MediaProjection dropped;
        MediaProjection.Callback callback;
        synchronized (LOCK) {
            dropped = projection;
            callback = projectionCallback;
            projection = null;
            projectionCallback = null;
            consentPending = false;
        }
        MAIN.removeCallbacks(IDLE_RELEASE);
        stopProjection(dropped, callback);
    }

    private static void stopProjection(MediaProjection proj, MediaProjection.Callback callback) {
        if (proj == null) { return; }
        if (callback != null) {
            try { proj.unregisterCallback(callback); } catch (Throwable ignored) { }
        }
        try { proj.stop(); } catch (Throwable ignored) { }
    }

    /* Release an idle grant even when no bridge call arrives. */
    private static final Runnable IDLE_RELEASE = new Runnable() {
        @Override public void run() {
            MediaProjection dropped;
            MediaProjection.Callback callback;
            synchronized (LOCK) {
                if (projection == null) { return; }
                long idle = SystemClock.elapsedRealtime() - lastUsedAt;
                if (idle < SESSION_IDLE_MS) {
                    MAIN.postDelayed(this, SESSION_IDLE_MS - idle + 1000L);
                    return;
                }
                dropped = projection;
                callback = projectionCallback;
                projection = null;
                projectionCallback = null;
            }
            stopProjection(dropped, callback);
            JawnCaptureService.stopPlayback();
            JawnLog.append("playback capture: consent idle; released");
        }
    };

    // --------------------------------------------------------------- helpers

    /** The usages the capture configuration matches, in one shape for both verbs. */
    private static JSONArray usageNames() {
        JSONArray usages = new JSONArray();
        usages.put("media");
        usages.put("game");
        usages.put("unknown");
        return usages;
    }

    private static JSONObject failure(JSONObject out, String error, String message) {
        try {
            out.put("ok", false);
            out.put("error", error);
            if (message != null && !message.isEmpty()) { out.put("message", message); }
        } catch (Throwable ignored) { }
        return out;
    }

    private static double rounded(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) { return -120.0; }
        return Math.round(value * 1000.0) / 1000.0;
    }
}
