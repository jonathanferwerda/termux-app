package com.jawnos.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

/**
 * The watch's two-tone voice acknowledgment on Android.
 *
 * A5 then E6 (low, then high) when listening starts, the pair reversed when it
 * stops. The same frequencies, lengths and gap the deck and watch play, so the
 * phone sounds like the rest of the house. The chime is its own short track on
 * the sonification usage; it never holds the microphone or the listener open.
 */
public final class JawnChime {
    private static final String LOG_TAG = "JawnChime";
    private static final int RATE = 16000;
    private static final double LOW_HZ = 880.0;
    private static final double HIGH_HZ = 1319.0;
    private static final int LOW_MS = 95;
    private static final int HIGH_MS = 65;
    private static final int GAP_MS = 12;
    private static final int AMP = 7000;

    private JawnChime() { }

    /** The listening chime: low then high. */
    public static void wake(Context context) {
        play(context, true);
    }

    /** The unlistening chime: high then low. */
    public static void done(Context context) {
        play(context, false);
    }

    private static void play(Context context, boolean wake) {
        if (context == null) { return; }
        new Thread(() -> {
            AudioTrack track = null;
            try {
                short[] pcm = pcm(wake);
                int bytes = pcm.length * 2;
                int minimum = AudioTrack.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
                track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(Math.max(bytes, minimum))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                    return;
                }
                track.write(pcm, 0, pcm.length);
                track.play();
                int ms = wake
                    ? LOW_MS + GAP_MS + HIGH_MS
                    : HIGH_MS + GAP_MS + LOW_MS;
                Thread.sleep(ms + 60L);
            } catch (Throwable t) {
                Log.w(LOG_TAG, "chime failed", t);
            } finally {
                if (track != null) {
                    try { track.stop(); } catch (Throwable ignored) { }
                    try { track.release(); } catch (Throwable ignored) { }
                }
            }
        }, "jawn-chime").start();
    }

    private static short[] pcm(boolean wake) {
        int low = RATE * LOW_MS / 1000;
        int high = RATE * HIGH_MS / 1000;
        int gap = RATE * GAP_MS / 1000;
        int[] first = tone(wake ? LOW_HZ : HIGH_HZ, wake ? low : high);
        int[] second = tone(wake ? HIGH_HZ : LOW_HZ, wake ? high : low);
        short[] out = new short[first.length + gap + second.length];
        int at = 0;
        for (int v : first) { out[at++] = (short) v; }
        for (int i = 0; i < gap; i++) { out[at++] = 0; }
        for (int v : second) { out[at++] = (short) v; }
        return out;
    }

    private static int[] tone(double hz, int samples) {
        int[] out = new int[Math.max(1, samples)];
        int edge = Math.max(1, RATE / 200);          // 5 ms fade, so it does not click
        for (int i = 0; i < out.length; i++) {
            double env = Math.min(1.0, Math.min((double) i / edge,
                (double) (out.length - 1 - i) / edge));
            out[i] = (int) Math.round(AMP * env
                * Math.sin(2.0 * Math.PI * hz * i / RATE));
        }
        return out;
    }
}
