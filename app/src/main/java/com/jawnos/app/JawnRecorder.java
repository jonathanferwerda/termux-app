package com.jawnos.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;

/**
 * Microphone fallback for the on-screen keyboard (window.JawnRecorder).
 *
 * The IME's WebView normally records its own clip with getUserMedia and
 * MediaRecorder. A WebView where that cannot start still needs the acoustic half
 * (prosody) that the text-only JawnSpeech recogniser cannot carry, so this bridge
 * records the same clip natively with AudioRecord and hands it back as a base64
 * WAV. The page posts it to /manager/dictate exactly like the browser clip: one
 * whole clip per start/stop, no silence endpointing.
 *
 * The app holds RECORD_AUDIO (declared in the manifest and granted through the
 * main WebView's microphone request); a Service cannot raise the system dialog,
 * so a missing grant is reported to the page rather than asked for.
 */
public final class JawnRecorder {

    private static final int RATE = 16000;
    private static final int MAX_SECONDS = 30;
    private static final int CHUNK = RATE / 5 * 2;   // 200 ms of 16-bit mono

    private final Context context;
    private final Consumer<String> js;
    private final Object lock = new Object();
    private Session session;

    public JawnRecorder(Context context, Consumer<String> js) {
        this.context = context;
        this.js = js;
    }

    private static final class Session {
        volatile boolean stop;
        volatile boolean discard;
        final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    }

    private void post(String script) {
        js.accept(script);
    }

    private void state(String state, String detail) {
        post("window.jawnRecorderState && window.jawnRecorderState("
            + JSONObject.quote(state) + ","
            + JSONObject.quote(detail == null ? "" : detail) + ");");
    }

    @JavascriptInterface
    public boolean available() {
        try {
            return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Begin one clip. `language` is informational: the page names the language on the POST. */
    @JavascriptInterface
    public void start(String language) {
        if (!available()) {
            state("error", "permission");
            return;
        }
        final Session s = new Session();
        synchronized (lock) {
            if (session != null) {
                return;
            }
            session = s;
        }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            synchronized (lock) { if (session == s) session = null; }
            state("error", "unavailable");
            return;
        }
        final int chunk = Math.max(min, CHUNK);
        final AudioRecord record;
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, chunk * 2);
        } catch (Throwable t) {
            synchronized (lock) { if (session == s) session = null; }
            state("error", "unavailable");
            return;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            try { record.release(); } catch (Throwable ignored) { }
            synchronized (lock) { if (session == s) session = null; }
            state("error", "unavailable");
            return;
        }
        Thread worker = new Thread(() -> loop(s, record, chunk), "jawn-recorder");
        worker.start();
    }

    /** Stop the clip; the worker posts the segment, then `stopped`. */
    @JavascriptInterface
    public void stop() {
        synchronized (lock) {
            if (session != null) {
                session.stop = true;
            }
        }
    }

    /** Stop and throw the clip away. */
    @JavascriptInterface
    public void cancel() {
        synchronized (lock) {
            if (session != null) {
                session.discard = true;
                session.stop = true;
            }
        }
    }

    private void loop(Session s, AudioRecord record, int chunk) {
        try {
            record.startRecording();
        } catch (Throwable t) {
            release(record);
            finish(s, "unavailable");
            return;
        }
        state("listening", "");
        byte[] buffer = new byte[chunk];
        int total = 0;
        final int cap = RATE * 2 * MAX_SECONDS;
        while (!s.stop && total < cap) {
            int count;
            try {
                count = record.read(buffer, 0, buffer.length);
            } catch (Throwable t) {
                break;
            }
            if (count > 0) {
                synchronized (s.pcm) { s.pcm.write(buffer, 0, count); }
                total += count;
            }
            else if (count < 0) {
                break;
            }
        }
        release(record);
        finish(s, null);
    }

    private void release(AudioRecord record) {
        try { record.stop(); } catch (Throwable ignored) { }
        try { record.release(); } catch (Throwable ignored) { }
    }

    private void finish(Session s, String error) {
        byte[] data;
        synchronized (s.pcm) {
            data = s.pcm.toByteArray();
            s.pcm.reset();
        }
        synchronized (lock) {
            if (session == s) {
                session = null;
            }
        }
        if (error != null) {
            state("error", error);
            return;
        }
        if (!s.discard && data.length > 0) {
            post("window.jawnRecorderSegment && window.jawnRecorderSegment("
                + JSONObject.quote(wavBase64(data)) + ",\"audio/wav\");");
        }
        state("stopped", "");
    }

    // 16-bit mono PCM at RATE, wrapped in a canonical 44-byte WAV header. The
    // manager converts with ffmpeg, so the header only has to be well formed.
    private static String wavBase64(byte[] pcm) {
        int n = pcm.length;
        byte[] header = new byte[44];
        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        header[16] = 16;                    // fmt chunk size
        header[20] = 1;                     // PCM
        header[22] = 1;                     // mono
        header[24] = (byte) (RATE & 0xff);
        header[25] = (byte) ((RATE >> 8) & 0xff);
        header[26] = (byte) ((RATE >> 16) & 0xff);
        header[27] = (byte) ((RATE >> 24) & 0xff);
        int byteRate = RATE * 2;
        header[28] = (byte) (byteRate & 0xff);
        header[29] = (byte) ((byteRate >> 8) & 0xff);
        header[30] = (byte) ((byteRate >> 16) & 0xff);
        header[31] = (byte) ((byteRate >> 24) & 0xff);
        header[32] = 2;                     // block align
        header[34] = 16;                    // bits per sample
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        int riff = 36 + n;
        header[4] = (byte) (riff & 0xff);
        header[5] = (byte) ((riff >> 8) & 0xff);
        header[6] = (byte) ((riff >> 16) & 0xff);
        header[7] = (byte) ((riff >> 24) & 0xff);
        header[40] = (byte) (n & 0xff);
        header[41] = (byte) ((n >> 8) & 0xff);
        header[42] = (byte) ((n >> 16) & 0xff);
        header[43] = (byte) ((n >> 24) & 0xff);
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + n);
        out.write(header, 0, header.length);
        out.write(pcm, 0, n);
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }
}
