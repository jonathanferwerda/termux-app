package com.jawnos.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.jawnos.R;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The phone's always-on wake word: a microphone foreground service running the
 * microWakeWord gate ({@link JawnWakeWord}) on 16 kHz mono PCM from Android's
 * AudioRecord.
 *
 * The house's Sound -> Voice controls start, stop and configure it through
 * {@link JawnWakeReceiver}'s JAWN_WAKE_WORD broadcast; the service writes the
 * same voice-state.json the desktop listener writes, so the Sound page and the
 * taskbar read one shape. A wake releases the microphone and hands it to the
 * companion overlay ({@link JawnCompanionOverlay#startFromWakeWord}), which
 * claims the room, plays the listening chime on a grant and opens the
 * recognizer. The service pauses while the overlay owns the microphone and
 * re-arms after the listening turn ends.
 */
public class JawnWakeService extends Service {

    private static final String TAG = "JawnWake";
    public static final String ACTION_START = "com.jawnos.app.WAKE_WORD_START";
    public static final String ACTION_STOP = "com.jawnos.app.WAKE_WORD_STOP";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_PREFERENCE = "preference";
    public static final String EXTRA_CUTOFF = "cutoff";
    public static final String EXTRA_STATE = "state";

    private static final String PREFS = "jawn_wake_word";
    private static final String KEY_MODE = "mode";
    private static final String KEY_PREFERENCE = "preference";
    private static final String CHANNEL = "jawn_wake_word";
    private static final int NOTIFICATION_ID = 0x4A57;

    private static volatile JawnWakeService instance;

    private volatile boolean stopRequested;
    private volatile boolean paused;
    private volatile boolean reloadRequested;
    private volatile long resumeHoldUntil;
    private volatile boolean running;
    private volatile int lastProb;

    private Thread worker;
    private JawnWakeWord.Detector detector;
    private String statePath = "";
    private String mode = JawnWakeWord.MODE_HEY_JAWN;
    private String preference = "auto";
    private float cutoff = 0.0f;
    private long lastWakeAt = 0L;

    // ------------------------------------------------------------------ public

    /** Start or reconfigure the wake-word listener. Writes an error state
     *  instead of starting when the microphone permission has not been
     *  granted, so the Sound page shows the reason. */
    public static void start(Context context, String mode, String preference,
                             String cutoff, String statePath) {
        if (context == null) { return; }
        String st = statePath == null ? "" : statePath;
        String m = validMode(mode);
        String p = validPreference(preference);
        if (!hasPermission(context)) {
            writeStateFile(st, 0, 0, 0, "the microphone permission is not granted", m, p, 0);
            return;
        }
        writeStateFile(st, 0, 0, 0, "", m, p, 0);
        Intent intent = new Intent(context, JawnWakeService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_MODE, m)
                .putExtra(EXTRA_PREFERENCE, p)
                .putExtra(EXTRA_CUTOFF, cutoff == null ? "" : cutoff)
                .putExtra(EXTRA_STATE, st);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Throwable t) {
            writeStateFile(st, 0, 0, 0, "the wake-word service could not start: " + t, m, p, 0);
        }
    }

    /** Stop the wake-word listener (no-op when it is not running). */
    public static void stop(Context context) {
        if (context == null) { return; }
        try { context.stopService(new Intent(context, JawnWakeService.class)); }
        catch (Throwable ignored) { }
        JawnWakeService s = instance;
        if (s != null) {
            s.stopRequested = true;
            s.stopSelf();
        }
    }

    /** Write a stopped state so the Sound reading settles immediately even
     *  when the service was not running to write it itself. */
    public static void writeStopped(String statePath, String mode, String preference) {
        writeStateFile(statePath, 0, 0, 0, "", validMode(mode),
                validPreference(preference), 0);
    }

    /** Hold the gate off while the companion owns the microphone. */
    public static void pause(Context context) {
        JawnWakeService s = instance;
        if (s != null) { s.paused = true; }
    }

    /** Re-arm after the companion's listening turn ends. */
    public static void resume(Context context) {
        JawnWakeService s = instance;
        if (s != null) {
            s.resumeHoldUntil = System.currentTimeMillis() + 700L;
            s.paused = false;
        }
    }

    public static boolean isRunning() {
        JawnWakeService s = instance;
        return s != null && s.running;
    }

    public static boolean hasPermission(Context context) {
        return context != null && ContextCompat.checkSelfPermission(context,
                Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private static String validMode(String mode) {
        String m = mode == null ? "" : mode.trim().toLowerCase();
        if (JawnWakeWord.MODE_HEY_JAWN.equals(m) || JawnWakeWord.MODE_JAWN_DO.equals(m)
                || JawnWakeWord.MODE_VAD.equals(m)) {
            return m;
        }
        return JawnWakeWord.MODE_HEY_JAWN;
    }

    private static String validPreference(String preference) {
        String p = preference == null ? "" : preference.trim().toLowerCase();
        if ("prefer".equals(p) || "avoid".equals(p) || "auto".equals(p)) { return p; }
        return "auto";
    }

    private static String modeLabel(String mode) {
        if (JawnWakeWord.MODE_VAD.equals(mode)) { return "any speech"; }
        if (JawnWakeWord.MODE_JAWN_DO.equals(mode)) { return "Jawn Do"; }
        return "Hey Jawn";
    }

    private static void writeStateFile(String path, int running, int gateReady,
                                       int prob, String error, String mode,
                                       String preference, long lastWake) {
        if (path == null || path.isEmpty()) { return; }
        try {
            JSONObject o = new JSONObject();
            o.put("running", running);
            o.put("gate_ready", gateReady);
            o.put("prob", prob);
            o.put("last_wake", lastWake);
            o.put("mode", mode == null ? "" : mode);
            o.put("preference", preference == null ? "auto" : preference);
            o.put("error", error == null ? "" : error);
            o.put("updated", System.currentTimeMillis());
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) { parent.mkdirs(); }
            File tmp = new File(path + ".tmp");
            byte[] bytes = o.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(bytes);
                }
                tmp.delete();
            }
            try {
                file.setReadable(true, true);
                file.setWritable(true, true);
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
    }

    private void publish(boolean gateReady, String error) {
        writeStateFile(statePath, running ? 1 : 0, gateReady ? 1 : 0, lastProb,
                error == null ? "" : error, mode, preference, lastWakeAt);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            return endService();
        }
        if (intent == null || !ACTION_START.equals(action)) {
            writeStateFile(statePath, 0, 0, 0, "no wake-word start was requested",
                    mode, preference, 0);
            stopSelf();
            return START_NOT_STICKY;
        }

        String m = intent.getStringExtra(EXTRA_MODE);
        String p = intent.getStringExtra(EXTRA_PREFERENCE);
        String c = intent.getStringExtra(EXTRA_CUTOFF);
        String st = intent.getStringExtra(EXTRA_STATE);
        if (st != null && !st.isEmpty()) { statePath = st; }
        String nextMode = validMode(m == null || m.isEmpty() ? mode : m);
        String nextPref = validPreference(p == null || p.isEmpty() ? preference : p);
        float nextCutoff = 0.0f;
        if (c != null && !c.trim().isEmpty()) {
            try {
                float v = Float.parseFloat(c.trim());
                if (v > 0.0f && v < 1.0f) { nextCutoff = v; }
            } catch (Throwable ignored) { }
        }
        boolean changed = !nextMode.equals(mode) || nextCutoff != cutoff
                || !nextPref.equals(preference);
        mode = nextMode;
        preference = nextPref;
        cutoff = nextCutoff;
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_MODE, mode)
                .putString(KEY_PREFERENCE, preference)
                .apply();

        if (!hasPermission(this)) {
            publish(false, "the microphone permission is not granted");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!startForegroundCompat()) {
            publish(false, "the wake-word foreground service was refused");
            stopSelf();
            return START_NOT_STICKY;
        }

        if (running && worker != null && worker.isAlive()) {
            if (changed) {
                reloadRequested = true;
                if (lastProb != 0) { lastProb = 0; }
            }
            publish(true, "");
            return START_NOT_STICKY;
        }

        stopRequested = false;
        paused = false;
        reloadRequested = false;
        resumeHoldUntil = 0L;
        lastWakeAt = 0L;
        lastProb = 0;
        running = true;
        publish(false, "");
        worker = new Thread(this::runLoop, "jawn-wake-word");
        worker.start();
        // A killed service is not restarted with a null intent: the house's
        // JAWN_WAKE_WORD start carries the mode, preference and state path.
        return START_NOT_STICKY;
    }

    private int endService() {
        stopRequested = true;
        running = false;
        Thread t = worker;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(300); } catch (Throwable ignored) { }
        }
        worker = null;
        writeStateFile(statePath, 0, 0, 0, "", mode, preference, lastWakeAt);
        stopForegroundCompat();
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        running = false;
        if (detector != null) {
            try { detector.close(); } catch (Throwable ignored) { }
            detector = null;
        }
        writeStateFile(statePath, 0, 0, 0, "", mode, preference, lastWakeAt);
        stopForegroundCompat();
        if (instance == this) { instance = null; }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- the loop

    private AudioRecord openRecord() {
        try {
            int min = AudioRecord.getMinBufferSize(JawnWakeWord.rate(),
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int buf = Math.max(min > 0 ? min : 1600, 320 * 2 * 4);
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(JawnWakeWord.rate())
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            AudioRecord record = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(buf)
                    .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                try { record.release(); } catch (Throwable ignored) { }
                return null;
            }
            return record;
        } catch (Throwable t) {
            return null;
        }
    }

    private void closeRecord(AudioRecord record) {
        if (record == null) { return; }
        try { record.stop(); } catch (Throwable ignored) { }
        try { record.release(); } catch (Throwable ignored) { }
    }

    private static void safeSleep(long ms) {
        try { Thread.sleep(ms); } catch (Throwable ignored) { }
    }

    private void runLoop() {
        JawnWakeWord.HighPass hp = new JawnWakeWord.HighPass();
        AudioRecord record = null;
        short[] pcm = new short[320];   // 20 ms at 16 kHz
        try {
            while (!stopRequested) {
                if (paused || System.currentTimeMillis() < resumeHoldUntil) {
                    if (record != null) {
                        closeRecord(record);
                        record = null;
                    }
                    safeSleep(100);
                    continue;
                }
                if (reloadRequested) {
                    reloadRequested = false;
                    if (detector != null) {
                        detector.close();
                        detector = null;
                    }
                    if (record != null) {
                        closeRecord(record);
                        record = null;
                    }
                }
                if (detector == null) {
                    try {
                        detector = new JawnWakeWord.Detector(this, mode, cutoff);
                        hp.reset();
                        detector.reset();
                        lastProb = 0;
                        publish(true, "");
                    } catch (Throwable t) {
                        publish(false, "the wake-word model could not load: " + t);
                        safeSleep(1000);
                        continue;
                    }
                }
                if (record == null) {
                    record = openRecord();
                    if (record == null) {
                        publish(false, "the microphone could not open");
                        safeSleep(1000);
                        continue;
                    }
                    hp.reset();
                    if (detector != null) { detector.reset(); }
                    try {
                        record.startRecording();
                    } catch (Throwable t) {
                        closeRecord(record);
                        record = null;
                        publish(false, "the microphone could not start: " + t);
                        safeSleep(1000);
                        continue;
                    }
                }
                int got;
                try {
                    got = record.read(pcm, 0, pcm.length);
                } catch (Throwable t) {
                    got = -1;
                }
                if (got <= 0) {
                    closeRecord(record);
                    record = null;
                    safeSleep(100);
                    continue;
                }
                hp.apply(pcm, got);
                int p = detector.feed(pcm, got);
                if (p < 0) { continue; }
                lastProb = p;
                if (!detector.overCutoff()) { continue; }
                long now = System.currentTimeMillis();
                if (now - lastWakeAt < 1500L) { continue; }
                lastWakeAt = now;
                publish(true, "");
                // Release the microphone before the overlay's recognizer opens
                // it, and stay paused until the overlay's turn ends.
                paused = true;
                closeRecord(record);
                record = null;
                JawnLog.append("wake word: detected (" + mode + " prob " + p + ")");
                try {
                    JawnCompanionOverlay.startFromWakeWord(
                            getApplicationContext(), p, 0);
                } catch (Throwable t) {
                    JawnLog.append("wake word: could not start listening: " + t);
                    paused = false;
                }
                resumeHoldUntil = Math.max(resumeHoldUntil, System.currentTimeMillis() + 1200L);
            }
        } finally {
            if (record != null) { closeRecord(record); }
            if (detector != null) {
                try { detector.close(); } catch (Throwable ignored) { }
                detector = null;
            }
            running = false;
        }
    }

    // --------------------------------------------------------------- foreground

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) { return; }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) { return; }
            if (nm.getNotificationChannel(CHANNEL) != null) { return; }
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    "Jawn wake word", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Jawn listens for the wake word");
            channel.setSound(null, null);
            nm.createNotificationChannel(channel);
        } catch (Throwable ignored) { }
    }

    private boolean startForegroundCompat() {
        try {
            Notification n = notification();
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
            return false;
        }
    }

    private void stopForegroundCompat() {
        try { stopForeground(Service.STOP_FOREGROUND_REMOVE); }
        catch (Throwable ignored) { }
    }

    private Notification notification() {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.jawn_logo)
                .setContentTitle("Jawn is listening")
                .setContentText("Waiting for \"" + modeLabel(mode) + "\"")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        try {
            Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (open != null) {
                PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                builder.setContentIntent(pi);
            }
        } catch (Throwable ignored) { }
        try {
            Intent stop = new Intent(this, JawnWakeService.class).setAction(ACTION_STOP);
            PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(0, "Stop", stopPi);
        } catch (Throwable ignored) { }
        return builder.build();
    }
}
