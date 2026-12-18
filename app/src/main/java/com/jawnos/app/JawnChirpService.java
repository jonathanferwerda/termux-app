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
 */
public class JawnChirpService extends Service {

    private static final String TAG = "JawnChirp";
    private static final String CHANNEL = "jawn_chirp";
    private static final int NOTIFICATION_ID = 7411;

    public static final String ACTION_CAPTURE = "com.jawnos.app.CHIRP_CAPTURE";
    public static final String ACTION_PLAY = "com.jawnos.app.CHIRP_PLAY";
    public static final String EXTRA_SECONDS = "seconds";
    public static final String EXTRA_OUT = "out";
    public static final String EXTRA_IN = "in";
    public static final String EXTRA_STATUS = "status";

    private static final int RATE = 48000;
    private static final int WARMUP_MS = 200;

    private volatile boolean stopRequested;

    /** Start a capture. The caller owns {@code out}; the status goes to {@code status}. */
    public static void startCapture(Context context, double seconds, String out, String status) {
        Intent intent = new Intent(context, JawnChirpService.class)
                .setAction(ACTION_CAPTURE)
                .putExtra(EXTRA_SECONDS, seconds)
                .putExtra(EXTRA_OUT, out == null ? "" : out)
                .putExtra(EXTRA_STATUS, status == null ? "" : status);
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
        final boolean play = ACTION_PLAY.equals(action);
        if (!play && !ACTION_CAPTURE.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        final String status = intent.getStringExtra(EXTRA_STATUS);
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
        stopRequested = false;

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                String answer;
                try {
                    answer = play ? playTake(in, seconds) : captureTake(seconds, out);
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
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // -------------------------------------------------------------- capture

    private String captureTake(double seconds, String path) throws Exception {
        if (seconds <= 0) seconds = 3d;
        if (seconds > 30d) seconds = 30d;
        File out = (path == null || path.trim().isEmpty())
                ? new File(new File(getFilesDir(), "chirp"), "phone.wav") : new File(path);
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return error("cannot create " + parent);
        }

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
                .setBufferSizeInBytes(Math.max(minimum, 9600))
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            return error("the built-in microphone would not open");
        }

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

        JSONObject answer = new JSONObject();
        answer.put("ok", 1);
        answer.put("op", "capture");
        answer.put("path", out.getPath());
        answer.put("rate", RATE);
        answer.put("channels", 1);
        answer.put("frames", frames);
        answer.put("seconds", frames / (double) RATE);
        answer.put("builtin", onBuiltin ? 1 : 0);
        return answer.toString();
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
        Notification notification = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.jawn_logo)
                .setContentTitle("JawnOS chirp")
                .setContentText(text)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, notification,
                        play ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                                : ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
            return false;
        }
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
    }
}
