package com.jawnos.app;

import java.util.UUID;

/**
 * The pure part of the UWB bridge: address parsing, the confidence names and
 * the peer's session UUID. Kept out of {@link JawnUwb} so
 * {@code JawnUwbSpecTest} can run it on a plain JVM - the ranging classes are
 * API 36 and throw from their stubs, so nothing here touches them.
 *
 * A UWB address is a short (2-byte) or extended (8-byte) address. Callers hand
 * it over as hex, with or without separators: "0A1B", "0a:1b", or an eight-byte
 * "AA-BB-CC-DD-EE-FF-00-11". Anything else is refused rather than guessed at.
 */
final class JawnUwbSpec {

    private JawnUwbSpec() { }

    /** The address bytes, or null when the text is not a short or extended UWB address. */
    static byte[] parseAddress(String text) {
        if (text == null) return null;
        String clean = text.trim();
        if (clean.startsWith("0x") || clean.startsWith("0X")) clean = clean.substring(2);
        clean = clean.replace(":", "").replace("-", "").replace(" ", "");
        if (clean.isEmpty()) return null;
        for (int i = 0; i < clean.length(); i++) {
            if (Character.digit(clean.charAt(i), 16) < 0) return null;
        }
        if (clean.length() != 4 && clean.length() != 16) return null;
        byte[] bytes = new byte[clean.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    /** RangingMeasurement's confidence as the house's word for it. */
    static String confidenceName(int confidence) {
        switch (confidence) {
            case 0: return "low";
            case 1: return "medium";
            case 2: return "high";
            default: return "unknown";
        }
    }

    /**
     * The same peer address always names the same RangingDevice in a session,
     * so a stop/start pair keeps its identity. The UUID is derived from the
     * address bytes and is never logged.
     */
    static UUID peerUuid(byte[] address) {
        return UUID.nameUUIDFromBytes(address);
    }

    /** Metres (or degrees) to two places, without the float noise. */
    static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
