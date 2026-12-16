package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import com.jawnos.shared.jawnos.JawnConstants;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One scheduled wake per navigation interval: the alarm that replaces a
 * permanently held Termux wake lock.
 *
 * It holds a CPU-only partial lock for up to {@link #WAKE_MS}, touches
 * {@code ~/.president/wake_ready} so the Perl tree knows the scheduler is alive,
 * and re-arms the next alarm. The Perl tree's utility runner ticks every five
 * seconds, so the window is long enough to run whatever is due (navigation,
 * health, mail, the slow code sync). Once that work is finished the lock is
 * released early - see {@link #releaseWhenIdle} - so the phone sleeps for the
 * rest of the interval instead of always burning the full 45 seconds. A peer
 * pulling rows from this machine renews the lock instead, and the Perl tree's
 * {@code ~/.president/wake_hold} lease keeps it up while a peer is about to
 * pull or is being served, so a sync is never cut in half by that window.
 *
 * This is separate from {@link JawnWakeReceiver}, which is the exported
 * {@code JAWN_WAKE} hook adb uses to start jawn from outside the app.
 *
 * No service and no notification: the app's foreground services keep this
 * process alive, and the wake lock's own timeout releases it.
 */
public class JawnScheduledWakeReceiver extends BroadcastReceiver {
    public static final String ACTION_WAKE = "com.jawnos.app.SCHEDULED_WAKE";
    private static final long WAKE_MS = 45_000L;
    private static final long POLL_MS = 2_000L;
    /** A fresh GPS fix requested by the beat is waited for at most this long. */
    private static final long FIX_WAIT_MS = 20_000L;
    /** While a peer is pulling rows from this phone, the lock is renewed. */
    private static final long RENEW_MS = 15_000L;
    /** A wake_hold touch is a lease this long; the Perl tree renews it. */
    private static final long WAKE_HOLD_MS = 60_000L;
    /** A runaway pull cannot hold the CPU forever. */
    private static final long MAX_HOLD_MS = 5 * 60_000L;

    /** Only the newest wake decides when the CPU may sleep: a re-armed alarm
     *  must not be released by the thread of the wake it replaced. */
    private static final AtomicLong generation = new AtomicLong();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_WAKE.equals(intent.getAction())) return;

        // The clock's exact alarm is independent of navigation: re-arm it on
        // every beat so a saved alarm is never missed because the location
        // service is resting.
        JawnClockAlarm.sync(context);

        // A stopped location service must not keep arming alarms: the Perl side
        // would read a fresh wake_ready and release its own lock for nothing.
        if (!JawnLocationService.isEnabled(context)) {
            JawnLocationService.cancelWake(context);
            JawnLocationService.clearReady(context);
            return;
        }

        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;

        // The app process also hosts the location foreground service, so it
        // outlives this callback; the timeout releases the lock on its own.
        PowerManager.WakeLock lock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "jawnos:scheduled-wake");
        lock.setReferenceCounted(false);
        lock.acquire(WAKE_MS);

        final long myGeneration = generation.incrementAndGet();
        final long started = System.currentTimeMillis();
        final Context app = context.getApplicationContext();

        JawnLocationService.touchReady(app);
        // The navigation pool may have moved since the last beat; take the new
        // pace for the next alarm and retune the GPS listener to it. At the
        // resting pace no listener is held, so this wake asks for the one fresh
        // fix the standing request used to deliver.
        JawnLocationService.retunePace();
        JawnLocationService.scheduleWake(app);
        JawnLocationService.wakeFix(app);

        Thread worker = new Thread(() -> releaseWhenIdle(app, lock, started, myGeneration),
                "jawn-scheduled-wake");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Sleep as soon as this wake has nothing left to do.
     *
     * The manager writes {@code ~/.president/utility_idle} after a tick that ran
     * no job, and removes it as soon as one starts, so a marker newer than this
     * wake's start means every due job has finished. The beat also requests a
     * fresh GPS fix; if that one-shot fix is still pending ({@link
     * JawnLocationService#fixPending()}) the lock is held only up to
     * {@link #FIX_WAIT_MS} from the start, then released anyway so a failed
     * indoor fix cannot keep the CPU awake. A music track keeps its own lock and
     * must not be cut short. The screen being on does not extend the hold (the
     * display keeps the device awake itself). A pull being served, or the
     * manager's wake_hold lease, renews the lock, with a five-minute hard cap so
     * a runaway peer cannot hold the CPU forever.
     */
    private static void releaseWhenIdle(Context context, PowerManager.WakeLock lock,
                                        long started, long myGeneration) {
        long fixDeadline = started + FIX_WAIT_MS;
        long hardDeadline = started + MAX_HOLD_MS;
        try {
            while (System.currentTimeMillis() < hardDeadline) {
                Thread.sleep(POLL_MS);
                if (generation.get() != myGeneration) return;
                if (!lock.isHeld()) return;
                // A peer is reading this phone's rows right now, or the manager
                // has a pull hold open. Renew our own lock and keep answering:
                // a pull must not be cut in half by the ordinary 45s window.
                if (syncPullActive(started) || wakeHoldActive(started)) {
                    lock.acquire(RENEW_MS);
                    continue;
                }
                if (musicWakeCount() > 0) continue;
                if (utilityIdleAt() < started) continue;
                if (JawnLocationService.fixPending()
                        && System.currentTimeMillis() < fixDeadline) continue;
                return;
            }
        } catch (InterruptedException ignored) {
        } finally {
            if (lock.isHeld()) lock.release();
        }
    }

    private static File presidentFile(String name) {
        return new File(new File(JawnConstants.TERMUX_HOME_DIR_PATH, ".president"), name);
    }

    /** When the manager last finished a utility tick with nothing due. */
    private static long utilityIdleAt() {
        File file = presidentFile("utility_idle");
        return file.exists() ? file.lastModified() : 0L;
    }

    /** Is a peer pulling rows from this machine right now? The manager touches
     *  {@code ~/.president/sync_pull} for every row batch it serves. A marker
     *  older than this wake is ignored: it belongs to a pull already finished. */
    private static boolean syncPullActive(long started) {
        File file = presidentFile("sync_pull");
        if (!file.exists()) return false;
        long at = file.lastModified();
        long now = System.currentTimeMillis();
        return at >= started && now - at < 15_000L;
    }

    /** The manager's hard hold: it touches {@code ~/.president/wake_hold} while a
     *  peer is about to pull or a batch is being served. A touch is a 60s lease,
     *  and the five-minute cap still bounds a runaway peer. */
    private static boolean wakeHoldActive(long started) {
        File file = presidentFile("wake_hold");
        if (!file.exists()) return false;
        long at = file.lastModified();
        long now = System.currentTimeMillis();
        return at >= started && now - at < WAKE_HOLD_MS;
    }

    /** How many tracks are holding the music stream's own wake lock. */
    private static int musicWakeCount() {
        File file = presidentFile("music_stream_wake");
        if (!file.exists()) return 0;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[32];
            int read = in.read(bytes);
            if (read <= 0) return 0;
            return Integer.parseInt(new String(bytes, 0, read, StandardCharsets.UTF_8).trim());
        } catch (Exception ignored) {
            return 0;
        }
    }
}
