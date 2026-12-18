package com.jawnos.app;

/**
 * The 44-byte canonical PCM WAV header, kept out of {@link JawnChirpService} so
 * a plain-JVM test can pin the byte layout without an Android device.
 *
 * <p>Every field is little-endian, exactly what {@code AudioRecord} and
 * {@code AudioTrack} hand back and take: RIFF/WAVE, a 16-byte fmt chunk naming
 * integer PCM, and a data chunk whose size the caller patches when the take
 * ends.
 */
final class JawnChirpWav {

    static final int HEADER_BYTES = 44;

    private JawnChirpWav() { }

    /** The header for {@code dataBytes} of 16-bit PCM. */
    static byte[] header(int rate, int channels, long dataBytes) {
        int bytesPerFrame = channels * 2;
        long riff = 36 + dataBytes;
        byte[] h = new byte[HEADER_BYTES];
        put(h, 0, "RIFF");
        putInt(h, 4, riff);
        put(h, 8, "WAVE");
        put(h, 12, "fmt ");
        putInt(h, 16, 16);
        h[20] = 1; h[21] = 0;                       // PCM
        h[22] = (byte) channels; h[23] = 0;
        putInt(h, 24, rate);
        putInt(h, 28, (long) rate * bytesPerFrame);
        h[32] = (byte) bytesPerFrame; h[33] = 0;
        h[34] = 16; h[35] = 0;
        put(h, 36, "data");
        putInt(h, 40, dataBytes);
        return h;
    }

    private static void put(byte[] h, int at, String text) {
        for (int i = 0; i < text.length(); i++) h[at + i] = (byte) text.charAt(i);
    }

    private static void putInt(byte[] h, int at, long value) {
        h[at] = (byte) (value & 0xFF);
        h[at + 1] = (byte) ((value >> 8) & 0xFF);
        h[at + 2] = (byte) ((value >> 16) & 0xFF);
        h[at + 3] = (byte) ((value >> 24) & 0xFF);
    }
}
