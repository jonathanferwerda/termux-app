package com.jawnos.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;

import com.jawnos.shared.jawnos.JawnConstants;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * The sound of a Clock alarm or timer, played by the app on Android's alarm
 * stream.
 *
 * The Perl side plays a desktop alarm through sox, but on a phone that lands on
 * the media stream, where the ringer's Do Not Disturb and the alarm volume do
 * not reach it. This player asks for {@link AudioAttributes#USAGE_ALARM}, so an
 * alarm rings through the alarm channel even when the media volume is down.
 *
 * The alarm sets the phone's alarm stream to the Clock's own Volume for the
 * ring, and puts the previous alarm-stream step back when the ring ends -
 * Dismiss, Snooze, a timer finishing, or the five-minute guard. The player's
 * gain then ramps from a quiet start to that level. The phone is left where
 * the person left it instead of being forced to maximum.
 *
 * An alarm's chime or long recording loops until Dismiss or Snooze, or its
 * five-minute guard; a timer's chime plays once. The watcher below checks the
 * house's own ring record every second, and a Dismiss also cancels a start
 * still waiting for the alarm's moment, so neither a missed dismiss broadcast
 * nor a dismissal during the exact wake's five-second lead can leave the phone
 * ringing. A Volume of 0% is a mute, set on the alarm stream's zero step rather
 * than forced up to one notch. An alarm also buzzes on the alarm stream's
 * usage, because a silent ringer and a routed-away audio stream can each hide
 * the sound.
 */
public final class JawnClockSound {
    private static final String LOG_TAG = "JawnClockSound";

    private static MediaPlayer player;
    private static Handler handler;
    private static Runnable ramp;
    private static Runnable guard;
    private static PowerManager.WakeLock wakeLock;
    private static String currentPath;
    private static long startedAt;
    /** The alarm stream's volume before the ring, so stop() can put it back. */
    private static AudioManager alarmAudio;
    private static int savedAlarmVolume = -1;
    /** True from the moment an alarm's sound starts until it stops. */
    private static boolean ringing;
    /** The house's ring record is polled while an alarm sounds. */
    private static Runnable watch;
    /** The buzzer, while an alarm rings. */
    private static Vibrator vibrator;
    private static final long WATCH_MS = 1000L;
    /** The start that waits for the alarm's own moment, so Dismiss can cancel it. */
    private static Handler scheduler;
    private static Runnable pendingStart;
    /** Bumped on every stop; a queued start from before it must not sound. */
    private static long startToken;
    /** Alarms answered just now, so a late or queued start cannot bring one back. */
    private static final java.util.Map<String, Long> answered = new java.util.HashMap<>();
    private static final long ANSWER_MS = 15_000L;

    private JawnClockSound() {}

    /**
     * @param relativePath a file below the jawn folder, e.g.
     *                     public/sounds/notifications/chime.mp3
     */
    public static synchronized void play(Context context, String relativePath, int volumePercent,
                                         int rampSeconds, boolean loop, int guardMs) {
        play(context, relativePath, volumePercent, rampSeconds, loop, guardMs, null);
    }

    /**
     * @param uuid the alarm's id, so the sound can stop when the house says
     *             the ring is over even if the dismiss broadcast was missed;
     *             null for a timer or a preview.
     */
    public static synchronized void play(Context context, String relativePath, int volumePercent,
                                         int rampSeconds, boolean loop, int guardMs, String uuid) {
        JawnSilence.attach(context);
        if (JawnSilence.active(context)) {
            // Silence is king: an alarm or timer may still draw its card, but
            // it must not play, and any ring already in flight is stopped.
            stop();
            return;
        }
        if (wasAnswered(uuid)) {
            Log.i(LOG_TAG, "alarm " + uuid + " was answered; not starting");
            return;
        }
        // The exact wake and jawn's ring broadcast arrive within a second of each
        // other; they describe one alarm, so the second one must not restart it.
        if (player != null && currentPath != null && currentPath.equals(relativePath)
                && System.currentTimeMillis() - startedAt < 5000L) {
            return;
        }
        stop();
        if (relativePath == null || relativePath.isEmpty()) return;
        File base = new File(JawnLauncher.getJawnDirPath(context));
        File file = new File(base, relativePath);
        // A caller may name ../../data/... ; only a sound below the jawn folder
        // is ever opened.
        try {
            String root = base.getCanonicalPath();
            String sound = file.getCanonicalPath();
            if (!sound.equals(root) && !sound.startsWith(root + File.separator)) {
                Log.w(LOG_TAG, "sound outside the jawn folder: " + relativePath);
                return;
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "unreadable sound path: " + relativePath);
            return;
        }
        if (!file.exists()) {
            Log.w(LOG_TAG, "sound missing: " + file.getAbsolutePath());
            return;
        }
        // Put the phone's alarm stream where the Clock says, and remember the
        // step it was on. A failure leaves the player gain doing the work.
        boolean streamSet = setAlarmVolume(context, volumePercent);
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            mp.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
            mp.setLooping(loop);
            mp.setOnCompletionListener(done -> restoreAlarmVolume());
            mp.setDataSource(file.getAbsolutePath());

            // The stream carries the chosen level when it moved; the player
            // gain is then full, and the ramp fades into it. If the stream
            // could not move, the gain carries the percentage instead.
            float target = streamSet ? 1f : Math.max(0f, Math.min(1f, volumePercent / 100f));
            final float start = rampSeconds > 0 ? target * 0.15f : target;
            mp.setVolume(start, start);
            mp.prepare();
            mp.start();
            player = mp;
            currentPath = relativePath;
            startedAt = System.currentTimeMillis();
            ringing = loop;
            // The watcher, the ramp and the guard all post through this
            // handler, so it has to exist before any of them starts.
            handler = new Handler(Looper.getMainLooper());
            if (loop && uuid != null && !uuid.isEmpty()) startWatch(uuid);
            // An alarm also buzzes. A silent ringer suppresses the channel's
            // vibration and the alarm stream can be routed away from the
            // phone, so the haptic is what makes a ring felt when it cannot
            // be heard.
            if (loop) startVibration(context);

            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jawnos:clock-sound");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) {
                    wakeLock.acquire(Math.max(60_000L, guardMs > 0 ? guardMs + 15_000L : 60_000L));
                }
            }

            if (rampSeconds > 0) {
                final long total = rampSeconds * 1000L;
                final long began = System.currentTimeMillis();
                final float from = start;
                final float to = target;
                ramp = new Runnable() {
                    @Override public void run() {
                        if (player == null) return;
                        float p = (System.currentTimeMillis() - began) / (float) total;
                        if (p > 1f) p = 1f;
                        float v = from + ((to - from) * p);
                        try { player.setVolume(v, v); } catch (Exception ignored) {}
                        if (p < 1f) handler.postDelayed(this, 250L);
                    }
                };
                handler.postDelayed(ramp, 250L);
            }
            else {
                try { mp.setVolume(target, target); } catch (Exception ignored) {}
            }

            if (guardMs > 0) {
                guard = new Runnable() {
                    @Override public void run() {
                        Log.i(LOG_TAG, "ring guard reached; stopping");
                        // An unanswered alarm's face comes down with its sound.
                        if (loop) JawnClockAlarmActivity.closeIfShowing();
                        stop();
                    }
                };
                handler.postDelayed(guard, guardMs);
            }
        } catch (Exception e) {
            Log.w(LOG_TAG, "could not play " + file.getAbsolutePath(), e);
            stop();
        }
    }

    /**
     * Start the alarm's sound at its own moment rather than at the five-second
     * lead the exact wake gives. The wait lives beside the player, so Dismiss,
     * Snooze or a change of schedule cancels it instead of letting a queued
     * start sound after the alarm was answered.
     */
    public static synchronized void playAt(Context context, String relativePath, int volumePercent,
                                           int rampSeconds, boolean loop, int guardMs, String uuid,
                                           long atMs) {
        long delay = atMs - System.currentTimeMillis();
        if (delay <= 100L) {
            play(context, relativePath, volumePercent, rampSeconds, loop, guardMs, uuid);
            return;
        }
        cancelStart();
        if (scheduler == null) scheduler = new Handler(Looper.getMainLooper());
        final Context app = context.getApplicationContext();
        final long token = startToken;
        pendingStart = new Runnable() {
            @Override public void run() {
                synchronized (JawnClockSound.class) {
                    if (token != startToken) return;
                    pendingStart = null;
                    play(app, relativePath, volumePercent, rampSeconds, loop, guardMs, uuid);
                }
            }
        };
        scheduler.postDelayed(pendingStart, delay);
        Log.i(LOG_TAG, "alarm sound waits " + delay + "ms for " + uuid);
    }

    /**
     * End the ring because it was answered. A start still waiting for the
     * alarm's moment is cancelled, and a late one is refused for a moment.
     */
    public static synchronized void dismiss(String uuid) {
        if (uuid != null && !uuid.isEmpty()) answered.put(uuid, System.currentTimeMillis());
        stop();
    }

    private static void cancelStart() {
        startToken++;
        if (pendingStart != null && scheduler != null) scheduler.removeCallbacks(pendingStart);
        pendingStart = null;
    }

    private static boolean wasAnswered(String uuid) {
        if (uuid == null || uuid.isEmpty()) return false;
        Long when = answered.get(uuid);
        if (when == null) return false;
        if (System.currentTimeMillis() - when > ANSWER_MS) {
            answered.remove(uuid);
            return false;
        }
        return true;
    }

    public static synchronized void stop() {
        cancelStart();
        if (handler != null) {
            if (ramp != null) handler.removeCallbacks(ramp);
            if (guard != null) handler.removeCallbacks(guard);
            if (watch != null) handler.removeCallbacks(watch);
        }
        ramp = null;
        guard = null;
        watch = null;
        ringing = false;
        stopVibration();
        handler = null;
        currentPath = null;
        if (player != null) {
            try { if (player.isPlaying()) player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        restoreAlarmVolume();
    }

    /** True while an alarm (not a timer or a preview) is sounding. */
    public static synchronized boolean isRinging() {
        return ringing && player != null;
    }

    /**
     * Follow the house's own ring record while the alarm sounds. The dismiss
     * broadcast is the fast path; this is the promise that a missed or frozen
     * broadcast cannot leave the phone ringing. The record is written on the
     * same device by the alarm worker, so it needs no network.
     */
    private static void startWatch(final String uuid) {
        final File file = new File(new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president"),
                "clock_rings.json");
        watch = new Runnable() {
            @Override public void run() {
                if (handler == null || !ringing) return;
                if (watchStopped(file, uuid)) {
                    Log.i(LOG_TAG, "house says the ring is over; stopping");
                    JawnClockAlarmActivity.closeIfShowing();
                    stop();
                    return;
                }
                handler.postDelayed(this, WATCH_MS);
            }
        };
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(watch, WATCH_MS);
    }

    /**
     * Has the house marked this ring stopped? Absent or unreadable state is
     * not a stop: the record must name the alarm and carry a stop that is at
     * or after its own start.
     */
    private static boolean watchStopped(File file, String uuid) {
        if (file == null || !file.exists()) return false;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), 1 << 20)];
            int read = in.read(bytes);
            if (read <= 0) return false;
            JSONObject rings = new JSONObject(new String(bytes, 0, read, StandardCharsets.UTF_8));
            JSONObject ring = rings.optJSONObject(uuid);
            if (ring == null) return false;
            long started = ring.optLong("started", 0L);
            long stopped = ring.optLong("stopped", 0L);
            return !ring.optBoolean("ringing", true) && started > 0L && stopped >= started;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Buzz the alarm while it rings. USAGE_ALARM keeps it going through a
     * silent ringer and Do Not Disturb, where the notification's own vibration
     * is suppressed; the pattern repeats until {@link #stop()} cancels it.
     */
    private static void startVibration(Context context) {
        stopVibration();
        try {
            Vibrator v;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager manager = (VibratorManager)
                        context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = manager == null ? null : manager.getDefaultVibrator();
            }
            else {
                v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) return;
            // Two pulses and a pause, over and over: unmistakable beside a
            // chime, and it keeps going for as long as the sound loops.
            long[] pattern = { 0L, 700L, 500L, 700L, 1200L };
            VibrationEffect effect = VibrationEffect.createWaveform(pattern, 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(effect, new VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM)
                        .build());
            }
            else {
                v.vibrate(effect);
            }
            vibrator = v;
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not vibrate", t);
        }
    }

    private static void stopVibration() {
        if (vibrator == null) return;
        try { vibrator.cancel(); } catch (Throwable ignored) {}
        vibrator = null;
    }

    /**
     * Move the alarm stream to the Clock's percentage of its steps. The phone's
     * own alarm volume is the scale, so 50% means half of this phone's alarm
     * stream, not half of an arbitrary maximum. The previous step is restored
     * when the sound ends.
     *
     * @return true when the ring can rely on the stream (including when it was
     *         already at that step), false when the caller should scale the
     *         player gain instead.
     */
    private static boolean setAlarmVolume(Context context, int volumePercent) {
        if (JawnSilence.active(context)) return false;
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            if (max <= 0) return false;
            int wanted = Math.round(max * Math.max(0, Math.min(100, volumePercent)) / 100f);
            // 0 is a real step - the alarm's mute - not a value to round up.
            if (wanted < 0) wanted = 0;
            if (wanted > max) wanted = max;
            int current = am.getStreamVolume(AudioManager.STREAM_ALARM);
            if (current == wanted) return true;
            alarmAudio = am;
            savedAlarmVolume = current;
            am.setStreamVolume(AudioManager.STREAM_ALARM, wanted, 0);
            Log.i(LOG_TAG, "alarm stream " + current + " -> " + wanted + " (" + volumePercent + "%)");
            return true;
        } catch (Exception e) {
            Log.w(LOG_TAG, "could not set the alarm stream", e);
            alarmAudio = null;
            savedAlarmVolume = -1;
            return false;
        }
    }

    private static void restoreAlarmVolume() {
        if (alarmAudio != null && savedAlarmVolume >= 0) {
            try {
                alarmAudio.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0);
                Log.i(LOG_TAG, "alarm stream restored to " + savedAlarmVolume);
            } catch (Exception ignored) {}
        }
        alarmAudio = null;
        savedAlarmVolume = -1;
        // If the house is quiet, the restored stream must go straight back to zero.
        JawnSilence.reassert();
    }
}
