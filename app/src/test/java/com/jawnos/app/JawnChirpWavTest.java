package com.jawnos.app;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;

/** The chirp WAV header, byte for byte, on a plain JVM. */
public class JawnChirpWavTest {

    private static int le16(byte[] b, int at) {
        return (b[at] & 0xFF) | ((b[at + 1] & 0xFF) << 8);
    }

    private static long le32(byte[] b, int at) {
        return (b[at] & 0xFFL) | ((b[at + 1] & 0xFFL) << 8)
                | ((b[at + 2] & 0xFFL) << 16) | ((b[at + 3] & 0xFFL) << 24);
    }

    private static String ascii(byte[] b, int at, int n) {
        return new String(b, at, n, StandardCharsets.US_ASCII);
    }

    @Test
    public void headerIsPcmMonoAtTheGivenRate() {
        byte[] h = JawnChirpWav.header(48000, 1, 96000);
        assertEquals(44, h.length);
        assertEquals("RIFF", ascii(h, 0, 4));
        assertEquals(36 + 96000, le32(h, 4));
        assertEquals("WAVE", ascii(h, 8, 4));
        assertEquals("fmt ", ascii(h, 12, 4));
        assertEquals(16, le32(h, 16));
        assertEquals(1, le16(h, 20));                 // integer PCM
        assertEquals(1, le16(h, 22));                 // mono
        assertEquals(48000, le32(h, 24));
        assertEquals(96000, le32(h, 28));             // 48000 * 2 bytes
        assertEquals(2, le16(h, 32));                 // one 16-bit frame
        assertEquals(16, le16(h, 34));
        assertEquals("data", ascii(h, 36, 4));
        assertEquals(96000, le32(h, 40));
    }

    @Test
    public void stereoHeaderNamesFourByteFrames() {
        byte[] h = JawnChirpWav.header(48000, 2, 0);
        assertEquals(2, le16(h, 22));
        assertEquals(4, le16(h, 32));
        assertEquals(192000, le32(h, 28));
        assertEquals(36, le32(h, 4));                 // empty take still has a RIFF size
    }
}
