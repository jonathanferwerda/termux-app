package com.jawnos.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.jawnos.R;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/**
 * The chirp's phone half: 48 kHz mono PCM in and out of the <em>built-in</em>
 * microphone and speaker, on Android's own AudioRecord/AudioTrack.
 *
 * <p>It deliberately does not use Oboe or the Studio's USB isochronous path.
 * The chirp is a short burst every slot, so a blocking AudioRecord read and an
 * AudioTrack write are the whole job: no graph, no resampling, no callback
 * thread, and nothing running between bursts.
 *
 * <p>Two constraints from the Studio:
 * <ul>
 *   <li>A running USB take owns the interface. The service refuses to start
 *       while {@link JawnUsbAudio#isLive()} is true, so a chirp never opens a
 *       second stream against a Studio take.</li>
 *   <li>Both streams are bound to the built-in device
 *       ({@code TYPE_BUILTIN_MIC} / {@code TYPE_BUILTIN_SPEAKER}) when the phone
 *       reports one, so a connected USB interface is not re-routed into the
 *       chirp.</li>
 * </ul>
 *
 * <p>The house drives it with an {@code am broadcast} to
 * {@link JawnWakeReceiver#CHIRP_ACTION}; the result is a JSON file the caller
 * names, so nothing here has to hold a socket open.
 *
 * <p>{@link #ACTION_LISTEN} keeps the same recorder on the slot clock instead
 * of taking one burst: wait for the next 2-second boundary, record one window,
 * merge a verified frame into the neighbour table, repeat - until
 * {@link #ACTION_LISTEN_STOP}. A microphone held by a call or another recorder
 * pauses the listener for a few seconds; it is never a reason to give up.
 */
public class JawnChirpService extends Service {

    private static final String TAG = "JawnChirp";
    private static final String CHANNEL = "jawn_chirp";
    private static final int NOTIFICATION_ID = 7411;

    public static final String ACTION_CAPTURE = "com.jawnos.app.CHIRP_CAPTURE";
    public static final String ACTION_PLAY = "com.jawnos.app.CHIRP_PLAY";
    /** The continuous listener: one window per slot, until ACTION_LISTEN_STOP. */
    public static final String ACTION_LISTEN = "com.jawnos.app.CHIRP_LISTEN";
    public static final String ACTION_LISTEN_STOP = "com.jawnos.app.CHIRP_LISTEN_STOP";
    public static final String EXTRA_SECONDS = "seconds";
    public static final String EXTRA_OUT = "out";
    public static final String EXTRA_IN = "in";
    public static final String EXTRA_STATUS = "status";
    /**
     * The derived chirp key, 32 raw bytes as hex: HMAC-SHA256 of
     * {@code jawnos/chirp/v1} keyed by the house secret. The app has no
     * reachable house secret of its own, so the caller hands it in here.
     * TODO: name the production source (the host that already holds the
     * secret should deliver the derived key) once one exists. Never log it.
     */
    public static final String EXTRA_KEY = "key";

    private static final int RATE = 48000;
    private static final int WARMUP_MS = 200;
    /** A busy microphone (a call, another recorder) waits this long, then retries. */
    private static final int LISTEN_BACKOFF_MS = 5000;
    /** Coarse enough to keep a slot's scan cheap, fine enough to catch a burst. */
    private static final int LISTEN_STEP_MS = 4;

    private volatile boolean stopRequested;
    private volatile boolean listenStop;
    /** In memory only: the derived key of the listener, never stored or logged. */
    private volatile String listenKey = "";
    private final Object listenLock = new Object();
    private Thread listenerThread;

    /** Start a capture. The caller owns {@code out}; the status goes to {@code status}. */
    public static void startCapture(Context context, double seconds, String out, String status) {
        startCapture(context, seconds, out, status, null);
    }

    /**
     * Start a capture that also parses the recorded PCM into the neighbour
     * table. {@code keyHex} is the derived chirp key; an empty or invalid key
     * leaves the table untouched and reports {@code heard: 0}.
     */
    public static void startCapture(Context context, double seconds, String out, String status,
            String keyHex) {
        Intent intent = new Intent(context, JawnChirpService.class)
                .setAction(ACTION_CAPTURE)
                .putExtra(EXTRA_SECONDS, seconds)
                .putExtra(EXTRA_OUT, out == null ? "" : out)
                .putExtra(EXTRA_STATUS, status == null ? "" : status)
                .putExtra(EXTRA_KEY, keyHex == null ? "" : keyHex);
        start(context, intent);
    }

    /** Play a 16-bit PCM WAV through the built-in speaker. */
    public static void startPlay(Context context, String in, String status) {
        Intent intent = new Intent(context, JawnChirpService.class)
                .setAction(ACTION_PLAY)
                .putExtra(EXTRA_IN, in == null ? "" : in)
                .putExtra(EXTRA_STATUS, status == null ? "" : status);
        start(context, intent);
    }

    /**
     * Start the continuous listener. It waits for the next 2-second slot,
     * records one window, verifies a burst into the neighbour table, and
     * repeats until {@link #stopListen}. {@code keyHex} is the derived chirp
     * key; without one the service stays visible and idle, never recording.
     */
    public static void startListen(Context context, String status, String keyHex) {
        Intent intent = new Intent(context, JawnChirpService.class)
                .setAction(ACTION_LISTEN)
                .putExtra(EXTRA_STATUS, status == null ? "" : status)
                .putExtra(EXTRA_KEY, keyHex == null ? "" : keyHex);
        start(context, intent);
    }

    /** End the listener and release the microphone. */
    public static void stopListen(Context context, String status) {
        Intent intent = new Intent(context, JawnChirpService.class)
                .setAction(ACTION_LISTEN_STOP)
                .putExtra(EXTRA_STATUS, status == null ? "" : status);
        start(context, intent);
    }

    private static void start(Context context, Intent intent) {
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Throwable t) {
            // Android 12+ refuses a background foreground-service start. The
            // house needs the reason, not a stack trace it cannot see.
            writeStatus(intent.getStringExtra(EXTRA_STATUS), error("the foreground "
                    + "service was refused: " + t.getClass().getSimpleName()));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "JawnOS chirp", NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        final String action = intent.getAction();
        // The listener spans slots and owns its own lifecycle; a capture and a
        // play are one take each and still stop the service when they end.
        if (ACTION_LISTEN.equals(action)) return startListening(intent);
        if (ACTION_LISTEN_STOP.equals(action)) return stopListening(intent);
        final boolean play = ACTION_PLAY.equals(action);
        if (!play && !ACTION_CAPTURE.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        final String status = intent.getStringExtra(EXTRA_STATUS);
        // One service, one notification, one microphone. A take arriving
        // under the listener is refused rather than fighting it for the mic
        // (and its own stopSelf would end the listener with it); with no
        // listener running the take behaves exactly as it always has.
        if (listeningNow()) {
            writeStatus(status, error("the chirp listener is running; stop it first"));
            return START_NOT_STICKY;
        }
        // A running USB take owns the phone's audio. Refuse before opening
        // anything, so the Studio's interface is never touched.
        if (JawnUsbAudio.shared(this).isLive()) {
            writeStatus(status, error("a USB take is running; the chirp yields to it"));
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!play && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            writeStatus(status, error("the microphone permission is not granted"));
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!startForegroundCompat(play ? "Playing a chirp" : "Listening for chirps", play)) {
            writeStatus(status, error("the chirp foreground service was refused"));
            stopSelf();
            return START_NOT_STICKY;
        }

        final double seconds = intent.getDoubleExtra(EXTRA_SECONDS, 0d);
        final String out = intent.getStringExtra(EXTRA_OUT);
        final String in = intent.getStringExtra(EXTRA_IN);
        final String key = intent.getStringExtra(EXTRA_KEY);
        stopRequested = false;

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                String answer;
                try {
                    answer = play ? playTake(in, seconds) : captureTake(seconds, out, key);
                } catch (Throwable t) {
                    answer = error("the chirp " + (play ? "playback" : "capture")
                            + " failed: " + t);
                }
                writeStatus(status, answer);
                stopForegroundCompat();
                stopSelf();
            }
        }, "jawn-chirp");
        worker.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        synchronized (listenLock) {
            listenStop = true;
            listenKey = "";
            Thread running = listenerThread;
            if (running != null) running.interrupt();
            listenLock.notifyAll();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // -------------------------------------------------------------- capture

    private AudioRecord openInput() {
        return openInput(9600);
    }

    /**
     * A 48 kHz mono recorder on the built-in microphone, or null if it will
     * not open. The listener asks for a queue of seconds, so the decode that
     * follows one read does not drop the audio arriving while it runs.
     */
    private AudioRecord openInput(int bufferBytes) {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int minimum = AudioRecord.getMinBufferSize(RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) minimum = RATE / 10 * 2;
        AudioRecord record = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, bufferBytes))
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            return null;
        }
        return record;
    }

    private String captureTake(double seconds, String path, String keyHex) throws Exception {
        if (seconds <= 0) seconds = 3d;
        if (seconds > 30d) seconds = 30d;
        File out = (path == null || path.trim().isEmpty())
                ? new File(new File(getFilesDir(), "chirp"), "phone.wav") : new File(path);
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return error("cannot create " + parent);
        }

        AudioRecord record = openInput();
        if (record == null) return error("the built-in microphone would not open");
        boolean onBuiltin = bindInput(record);
        writeWavHeader(out, RATE, 1, 0);
        long frames = 0;
        byte[] buffer = new byte[4096];
        RandomAccessFile file = new RandomAccessFile(out, "rw");
        try {
            file.seek(44);
            record.startRecording();
            // The first block after start is the ADC settling, not the room.
            int warm = RATE * WARMUP_MS / 1000 * 2;
            while (warm > 0 && !stopRequested) {
                int read = record.read(buffer, 0, Math.min(buffer.length, warm));
                if (read <= 0) break;
                warm -= read;
            }
            long want = (long) (seconds * RATE) * 2L;
            while (frames * 2 < want && !stopRequested) {
                int read = record.read(buffer, 0, (int) Math.min(buffer.length, want - frames * 2));
                if (read <= 0) break;
                file.write(buffer, 0, read);
                frames += read / 2;
            }
        } finally {
            try { record.stop(); } catch (Throwable ignored) { }
            record.release();
            patchWavSizes(file, frames * 2);
            file.close();
        }

        // The capture is already on disk; parse it without letting a decode
        // failure turn a good take into an error. heard is 0 when no frame
        // verifies, and the table is only touched by a verified frame.
        int heard = 0;
        int neighbours = liveNeighbours();
        try {
            JawnChirpFrame.Neighbour row = listenCapture(out, keyHex);
            if (row != null) {
                heard = 1;
                neighbours = writeNeighbour(row);
            }
        } catch (Throwable ignored) {
            // A parse failure is reported as heard: 0, not as a failed capture.
        }

        JSONObject answer = new JSONObject();
        answer.put("ok", 1);
        answer.put("op", "capture");
        answer.put("path", out.getPath());
        answer.put("rate", RATE);
        answer.put("channels", 1);
        answer.put("frames", frames);
        answer.put("seconds", frames / (double) RATE);
        answer.put("builtin", onBuiltin ? 1 : 0);
        answer.put("heard", heard);
        answer.put("neighbours", neighbours);
        return answer.toString();
    }

    // -------------------------------------------------------- neighbour table

    /** Parse the derived key as hex. An invalid key is empty, never logged. */
    private static byte[] parseKey(String hex) {
        if (hex == null) return new byte[0];
        String text = hex.trim();
        int n = text.length();
        if (n < 8 || n > 256 || (n & 1) != 0) return new byte[0];
        byte[] out = new byte[n / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(text.charAt(2 * i), 16);
            int lo = Character.digit(text.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) return new byte[0];
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** The captured 48 kHz mono PCM, or an empty array for another format. */
    private static short[] readPcm(File file) throws Exception {
        Wav wav = readWav(file);
        if (wav == null || wav.rate != RATE || wav.channels != 1 || wav.dataBytes < 2) {
            return new short[0];
        }
        byte[] data = new byte[(int) wav.dataBytes];
        RandomAccessFile in = new RandomAccessFile(file, "r");
        try {
            in.seek(wav.dataOffset);
            in.readFully(data);
        } finally {
            in.close();
        }
        return JawnChirpFrame.pcmFromBytes(data);
    }

    /** A verified neighbour row from the capture, or null when none verifies. */
    private JawnChirpFrame.Neighbour listenCapture(File wav, String keyHex) throws Exception {
        byte[] key = parseKey(keyHex);
        if (key.length == 0) return null;
        short[] pcm = readPcm(wav);
        JawnChirpFrame.Decoded scan = JawnChirpFrame.scan(pcm, 0, 400, 4, 3, 4);
        if (scan == null || !scan.ok) return null;
        JawnChirpFrame.Frame frame = JawnChirpFrame.decodeFrame(scan.bytes);
        return JawnChirpFrame.neighbour(frame, key, System.currentTimeMillis(),
                JawnChirpFrame.NEIGHBOUR_MS, scan.quality);
    }

    private File neighbourFile() {
        return new File(getFilesDir(), "chirp_neighbours.json");
    }

    /** The live rows of the table, or an empty table when it is absent or damaged. */
    private static JSONObject readNeighbours(File file, long now) {
        JSONObject table = new JSONObject();
        if (file == null || !file.isFile()) return table;
        try {
            byte[] raw = new byte[(int) file.length()];
            FileInputStream in = new FileInputStream(file);
            try {
                in.read(raw);
            } finally {
                in.close();
            }
            JSONObject parsed = new JSONObject(new String(raw, "UTF-8"));
            java.util.Iterator<String> keys = parsed.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                JSONObject row = parsed.optJSONObject(name);
                if (row != null && row.optLong("until", 0) > now) table.put(name, row);
            }
        } catch (Throwable ignored) {
            return new JSONObject();
        }
        return table;
    }

    /** Merge one row and publish the table atomically, private to this app. */
    private int writeNeighbour(JawnChirpFrame.Neighbour row) throws Exception {
        File file = neighbourFile();
        JSONObject table = readNeighbours(file, row.heardAt);
        String name = Integer.toString(row.origin);
        JSONObject entry = table.optJSONObject(name);
        if (entry == null) entry = new JSONObject();
        entry.put("origin", row.origin);
        entry.put("roles", row.roles);
        entry.put("state", row.state);
        entry.put("slot", row.slot);
        entry.put("heard_at", row.heardAt);
        entry.put("until", Math.max(row.until, entry.optLong("until", 0)));
        // A relayed copy must not erase a live direct lease.
        entry.put("direct_until", Math.max(row.directUntil, entry.optLong("direct_until", 0)));
        entry.put("relayed", row.relayed ? 1 : 0);
        entry.put("quality", row.quality);
        table.put(name, entry);

        File temp = new File(file.getPath() + ".part");
        FileOutputStream out = new FileOutputStream(temp, false);
        try {
            out.write(table.toString().getBytes("UTF-8"));
        } finally {
            out.close();
        }
        makePrivate(temp);
        if (!temp.renameTo(file)) {
            try {
                java.nio.file.Files.move(temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) { }
        }
        makePrivate(file);
        return liveNeighbours();
    }

    private int liveNeighbours() {
        try {
            return readNeighbours(neighbourFile(), System.currentTimeMillis()).length();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Mode 0600: only this app's UID may read or write the table. */
    private static void makePrivate(File file) {
        try {
            file.setReadable(false, false);
            file.setWritable(false, false);
            file.setExecutable(false, false);
            file.setReadable(true, true);
            file.setWritable(true, true);
        } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------- playback

    private String playTake(String path, double seconds) throws Exception {
        if (path == null || path.trim().isEmpty()) {
            return error("no WAV path was given");
        }
        File in = new File(path);
        if (!in.isFile()) return error("no WAV at " + path);

        Wav wav = readWav(in);
        if (wav == null) return error("the WAV is not 16-bit PCM: " + path);
        if (wav.rate < 8000 || wav.rate > 96000 || wav.channels < 1 || wav.channels > 2) {
            return error("the WAV format is not supported: " + wav.rate + " Hz, "
                    + wav.channels + " ch");
        }

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(wav.rate)
                .setChannelMask(wav.channels == 2
                        ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO)
                .build();
        int frameBytes = wav.channels * 2;
        int minimum = AudioTrack.getMinBufferSize(wav.rate,
                wav.channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) minimum = wav.rate / 10 * frameBytes;

        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, wav.rate / 10 * frameBytes))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            return error("the built-in speaker would not open");
        }
        boolean onBuiltin = bindOutput(track);

        long frames = 0;
        byte[] buffer = new byte[4096];
        RandomAccessFile file = new RandomAccessFile(in, "r");
        try {
            file.seek(wav.dataOffset);
            track.play();
            long want = (seconds > 0) ? (long) (seconds * wav.rate) * frameBytes
                    : wav.dataBytes;
            long done = 0;
            while (done < want && !stopRequested) {
                int read = file.read(buffer, 0, (int) Math.min(buffer.length, want - done));
                if (read <= 0) break;
                int written = track.write(buffer, 0, read);
                if (written <= 0) break;
                done += written;
                frames += written / frameBytes;
            }
            // Let the queue play out: stopping immediately cuts the tag byte.
            // The stream's buffer is about 100 ms, so wait a little longer.
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            try { track.stop(); } catch (Throwable ignored) { }
        } finally {
            try { track.pause(); } catch (Throwable ignored) { }
            track.flush();
            track.release();
            file.close();
        }

        JSONObject answer = new JSONObject();
        answer.put("ok", 1);
        answer.put("op", "play");
        answer.put("path", in.getPath());
        answer.put("rate", wav.rate);
        answer.put("channels", wav.channels);
        answer.put("frames", frames);
        answer.put("seconds", frames / (double) wav.rate);
        answer.put("builtin", onBuiltin ? 1 : 0);
        return answer.toString();
    }

    // --------------------------------------------------------------- listening

    /** True while the listener thread is alive, whether it records or idles. */
    private boolean listeningNow() {
        synchronized (listenLock) {
            return listenerThread != null && listenerThread.isAlive();
        }
    }

    /**
     * Begin the continuous listener: the service holds the foreground for as
     * long as it runs, and {@link #ACTION_LISTEN_STOP} ends it. A start while
     * a loop is already running keeps that loop's key; stop it to change key.
     */
    private int startListening(Intent intent) {
        final String status = intent.getStringExtra(EXTRA_STATUS);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            writeStatus(status, error("the microphone permission is not granted"));
            stopSelf();
            return START_NOT_STICKY;
        }
        // Unlike a one-shot take, the listener does not refuse a live USB
        // take: the loop backs off and tries the microphone again, so a
        // Studio session can begin and end underneath it.
        if (!startForegroundCompat("Listening for chirps",
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)) {
            writeStatus(status, error("the chirp foreground service was refused"));
            stopSelf();
            return START_NOT_STICKY;
        }
        final String key = intent.getStringExtra(EXTRA_KEY);
        final String path = listenStatusPath(status);
        synchronized (listenLock) {
            if (listenerThread != null && listenerThread.isAlive()) {
                // An idle loop picks up a new key; a running one keeps its own,
                // so a second start never stacks a second recorder.
                listenKey = key == null ? "" : key;
                listenLock.notifyAll();
                return START_NOT_STICKY;
            }
            listenKey = key == null ? "" : key;
            listenStop = false;
            listenerThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        listenLoop(path);
                    } catch (Throwable t) {
                        writeStatus(path, error("the chirp listener failed: " + t));
                    }
                    synchronized (listenLock) {
                        listenerThread = null;
                    }
                    stopForegroundCompat();
                    stopSelf();
                }
            }, "jawn-chirp-listen");
            listenerThread.start();
        }
        return START_NOT_STICKY;
    }

    /**
     * End the listener. A running loop writes the final status and stops the
     * service itself; a stop that finds no loop (the listener was idle, or the
     * service was started only to be stopped) leaves from here.
     */
    private int stopListening(Intent intent) {
        final String status = intent.getStringExtra(EXTRA_STATUS);
        boolean running;
        synchronized (listenLock) {
            listenStop = true;
            listenKey = "";
            Thread thread = listenerThread;
            running = thread != null && thread.isAlive();
            if (thread != null) thread.interrupt();
            listenLock.notifyAll();
        }
        if (!running) {
            // A stop may be the only intent this service ever saw: satisfy the
            // foreground contract before leaving, or Android 12+ fails the
            // startForegroundService() that brought us here.
            startForegroundCompat("Chirp listener stopped",
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            writeStatus(listenStatusPath(status),
                    listenStatus(false, 0, 0, 0, liveNeighbours(), null, null));
            stopForegroundCompat();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /**
     * Wait for the next boundary, record one window, parse it into the
     * neighbour table, repeat. A microphone that will not open or read (a
     * call, another recorder) is a pause, not an end: release it, wait a few
     * seconds, open it again. The key stays in memory and out of every log.
     */
    private void listenLoop(String path) {
        String hex = listenKey == null ? "" : listenKey;
        byte[] key = parseKey(hex);
        AudioRecord record = null;
        int carried = 0;   // the previous window's tail, already in this one
        int cycles = 0;
        int heardTotal = 0;
        JSONObject last = null;
        // One window of PCM, reused every slot: 2.1 s at 48 kHz is ~197 kB.
        short[] window = new short[JawnChirpSlots.windowSamples(RATE)];
        try {
            while (!stopRequested && !listenStop) {
                if (key.length == 0) {
                    // Nothing could verify without the key, so record nothing
                    // at all: say so on the phone and hold until a stop or a
                    // key arrives.
                    updateNotification("Chirp listener idle: no key");
                    writeStatus(path, listenStatus(false, cycles, 0, heardTotal,
                            liveNeighbours(), last,
                            "no chirp key was given; the listener is idle"));
                    waitForStopOrKey(hex);
                    hex = listenKey == null ? "" : listenKey;
                    key = parseKey(hex);
                    continue;
                }
                if (JawnUsbAudio.shared(this).isLive()) {
                    record = releaseInput(record);
                    carried = 0;
                    updateNotification("Chirp listener paused: a USB take is running");
                    sleepWhileListening(LISTEN_BACKOFF_MS);
                    continue;
                }
                // Only a fresh recorder (the first window, or the first after
                // a pause) waits: every later window starts where the last one
                // ended, on the boundary.
                if (carried == 0) {
                    long wait = JawnChirpSlots.waitMs(System.currentTimeMillis());
                    if (wait > 0) {
                        sleepWhileListening(wait);
                        continue;
                    }
                }
                try {
                    if (record == null) {
                        // Two seconds of queue: the slot's decode runs while
                        // the driver holds the next slot's audio, so the reads
                        // stay one slot apart and no boundary is dropped.
                        record = openInput(RATE * 4);
                        if (record == null) {
                            throw new Exception("the built-in microphone would not open");
                        }
                        bindInput(record);
                        record.startRecording();
                        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                            throw new Exception("the microphone did not start");
                        }
                    }
                    if (carried > 0) {
                        // This window's lead is the previous window's tail, so
                        // consecutive windows meet on the boundary and every
                        // slot is heard, not every other one.
                        System.arraycopy(window, window.length - carried, window, 0, carried);
                    }
                    boolean complete = readWindow(record, window, carried);
                    if (!complete) break;   // the house stopped us mid-window
                    carried = JawnChirpSlots.leadSamples(RATE);
                    cycles++;
                    JawnChirpFrame.Neighbour row = decodeWindow(window, key);
                    int heard = 0;
                    int neighbours;
                    if (row != null) {
                        heard = 1;
                        heardTotal++;
                        last = neighbourStatus(row);
                        neighbours = writeNeighbour(row);
                    } else {
                        neighbours = liveNeighbours();
                    }
                    writeStatus(path, listenStatus(true, cycles, heard, heardTotal,
                            neighbours, last, null));
                    updateNotification(heard > 0
                            ? "Heard a chirp: " + neighbours + " neighbours"
                            : "Listening for chirps: " + neighbours + " neighbours");
                } catch (Throwable t) {
                    // A call or another recorder took the microphone. Let go of
                    // it, say so, and try the next window in a few seconds.
                    record = releaseInput(record);
                    carried = 0;
                    writeStatus(path, listenStatus(true, cycles, 0, heardTotal,
                            liveNeighbours(), last, "the microphone is busy: " + t));
                    updateNotification("Chirp listener paused: the microphone is busy");
                    sleepWhileListening(LISTEN_BACKOFF_MS);
                }
            }
        } finally {
            releaseInput(record);
        }
        writeStatus(path, listenStatus(false, cycles, 0, heardTotal, liveNeighbours(), last, null));
    }

    /**
     * Fill the window from {@code at} to its end. The read blocks, so the loop
     * sleeps in the driver rather than polling; a short read means the source
     * was taken away, and the caller backs off.
     *
     * @return false when a stop arrived before the window was full
     */
    private boolean readWindow(AudioRecord record, short[] pcm, int at) throws Exception {
        while (at < pcm.length) {
            if (stopRequested || listenStop) return false;
            int read = record.read(pcm, at, pcm.length - at);
            if (read <= 0) throw new Exception("the microphone read returned " + read);
            at += read;
        }
        return true;
    }

    /** A verified neighbour row from one window, or null when none verifies. */
    private static JawnChirpFrame.Neighbour decodeWindow(short[] pcm, byte[] key) {
        JawnChirpFrame.Decoded scan = JawnChirpFrame.scan(pcm, 0, JawnChirpSlots.SCAN_MS,
                LISTEN_STEP_MS, 3, 4);
        if (scan == null || !scan.ok) return null;
        JawnChirpFrame.Frame frame = JawnChirpFrame.decodeFrame(scan.bytes);
        if (frame == null) return null;
        return JawnChirpFrame.neighbour(frame, key, System.currentTimeMillis(),
                JawnChirpFrame.NEIGHBOUR_MS, scan.quality);
    }

    /** The last verified frame as the status reports it; the key is not in it. */
    private static JSONObject neighbourStatus(JawnChirpFrame.Neighbour row) {
        JSONObject out = new JSONObject();
        try {
            out.put("origin", row.origin);
            out.put("roles", row.roles);
            out.put("state", row.state);
            out.put("slot", row.slot);
            out.put("heard_at", row.heardAt);
            out.put("direct", row.directUntil > 0 ? 1 : 0);
            out.put("relayed", row.relayed ? 1 : 0);
            out.put("quality", row.quality);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * The listen status: listening, the windows seen, the last window's
     * verdict, the table size, and the last verified origin and roles.
     * {@code ok} is zero only when the listener cannot run at all.
     */
    private static String listenStatus(boolean listening, int cycles, int heard, int heardTotal,
            int neighbours, JSONObject last, String error) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", listening || error == null ? 1 : 0);
            out.put("op", "listen");
            out.put("listening", listening ? 1 : 0);
            out.put("cycles", cycles);
            out.put("heard", heard);
            out.put("heard_total", heardTotal);
            out.put("neighbours", neighbours);
            if (last != null) out.put("last", last);
            if (error != null) out.put("error", error);
            out.put("at", System.currentTimeMillis());
        } catch (Throwable ignored) {
            return error(error == null ? "the chirp listener reported an error" : error);
        }
        return out.toString();
    }

    /** The caller's status path, or a default beside the neighbour table. */
    private String listenStatusPath(String status) {
        if (status != null && !status.trim().isEmpty()) return status;
        return new File(getFilesDir(), "chirp_listen.json").getPath();
    }

    /** Sleep, but wake at once when the house stops us. */
    private void sleepWhileListening(long ms) {
        long until = System.currentTimeMillis() + ms;
        while (!stopRequested && !listenStop) {
            long left = until - System.currentTimeMillis();
            if (left <= 0) return;
            try {
                Thread.sleep(left);
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }

    /** Hold the key-less listener until a stop, or until a key arrives. */
    private void waitForStopOrKey(String hex) {
        synchronized (listenLock) {
            while (!stopRequested && !listenStop && hex.equals(listenKey)) {
                try {
                    listenLock.wait(60_000L);
                } catch (InterruptedException ignored) {
                    // a stop and a new key both notify; the loop re-checks
                }
            }
        }
    }

    /** Stop and release a recorder; null in, null out, so {@code record = ...} reads. */
    private static AudioRecord releaseInput(AudioRecord record) {
        if (record == null) return null;
        try { record.stop(); } catch (Throwable ignored) { }
        try { record.release(); } catch (Throwable ignored) { }
        return null;
    }

    // ---------------------------------------------------------- built-in I/O

    private boolean bindInput(AudioRecord record) {
        AudioManager manager = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioDeviceInfo builtin = pick(manager, AudioManager.GET_DEVICES_INPUTS,
                AudioDeviceInfo.TYPE_BUILTIN_MIC);
        return builtin != null && record.setPreferredDevice(builtin);
    }

    private boolean bindOutput(AudioTrack track) {
        AudioManager manager = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioDeviceInfo builtin = pick(manager, AudioManager.GET_DEVICES_OUTPUTS,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        return builtin != null && track.setPreferredDevice(builtin);
    }

    private static AudioDeviceInfo pick(AudioManager manager, int direction, int type) {
        if (manager == null) return null;
        AudioDeviceInfo[] devices = manager.getDevices(direction);
        if (devices == null) return null;
        for (AudioDeviceInfo device : devices) {
            if (device != null && device.getType() == type) return device;
        }
        return null;
    }

    // ------------------------------------------------------------------ WAV

    private static final class Wav {
        int rate;
        int channels;
        int bits;
        long dataOffset;
        long dataBytes;
    }

    /** Read the fmt/data chunks; refuse anything but 16-bit PCM. */
    private static Wav readWav(File file) throws Exception {
        RandomAccessFile in = new RandomAccessFile(file, "r");
        try {
            byte[] head = new byte[12];
            in.readFully(head);
            if (!"RIFF".equals(new String(head, 0, 4, "US-ASCII"))
                    || !"WAVE".equals(new String(head, 8, 4, "US-ASCII"))) {
                return null;
            }
            Wav wav = new Wav();
            long length = in.length();
            long at = 12;
            while (at + 8 <= length) {
                in.seek(at);
                byte[] chunk = new byte[8];
                in.readFully(chunk);
                String id = new String(chunk, 0, 4, "US-ASCII");
                long size = (chunk[4] & 0xFFL) | ((chunk[5] & 0xFFL) << 8)
                        | ((chunk[6] & 0xFFL) << 16) | ((chunk[7] & 0xFFL) << 24);
                if ("fmt ".equals(id) && size >= 16) {
                    byte[] fmt = new byte[16];
                    in.readFully(fmt);
                    int tag = (fmt[0] & 0xFF) | ((fmt[1] & 0xFF) << 8);
                    wav.channels = (fmt[2] & 0xFF) | ((fmt[3] & 0xFF) << 8);
                    wav.rate = (fmt[4] & 0xFF) | ((fmt[5] & 0xFF) << 8)
                            | ((fmt[6] & 0xFF) << 16) | ((fmt[7] & 0xFF) << 24);
                    wav.bits = (fmt[14] & 0xFF) | ((fmt[15] & 0xFF) << 8);
                    if (tag != 1 || wav.bits != 16) return null;
                } else if ("data".equals(id)) {
                    wav.dataOffset = at + 8;
                    wav.dataBytes = Math.min(size, length - wav.dataOffset);
                    if (wav.rate > 0) return wav;
                }
                at += 8 + size + (size & 1);
            }
            return null;
        } finally {
            in.close();
        }
    }

    private static void writeWavHeader(File file, int rate, int channels, long dataBytes)
            throws Exception {
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write(JawnChirpWav.header(rate, channels, dataBytes));
        } finally {
            out.close();
        }
    }

    private static void patchWavSizes(RandomAccessFile file, long dataBytes) throws Exception {
        file.seek(0);
        file.write(JawnChirpWav.header(RATE, 1, dataBytes));
    }

    // ---------------------------------------------------------- built-in I/O

    private static void writeStatus(String path, String json) {
        if (path == null || path.trim().isEmpty()) return;
        File file = new File(path);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File temp = new File(file.getPath() + ".part");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(temp, false);
            out.write(json.getBytes("UTF-8"));
        } catch (Throwable t) {
            Log.w(TAG, "could not write " + path, t);
        } finally {
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) { }
            }
        }
        if (!temp.renameTo(file)) {
            try {
                java.nio.file.Files.move(temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) { }
        }
    }

    private static String error(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", 0);
            out.put("error", message);
        } catch (Throwable ignored) {
            return "{\"ok\":0,\"error\":\"the chirp service reported an error\"}";
        }
        return out.toString();
    }

    private boolean startForegroundCompat(String text, boolean play) {
        return startForegroundCompat(text, play
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    }

    private boolean startForegroundCompat(String text, int type) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, notification(text), type);
            } else {
                startForeground(NOTIFICATION_ID, notification(text));
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
            return false;
        }
    }

    /** Update the running listener's notification in place, without a new alert. */
    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.notify(NOTIFICATION_ID, notification(text));
        } catch (Throwable ignored) {
        }
    }

    private Notification notification(String text) {
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.jawn_logo)
                .setContentTitle("JawnOS chirp")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
    }
}
