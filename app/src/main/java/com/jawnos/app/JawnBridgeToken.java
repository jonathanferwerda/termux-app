package com.jawnos.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The token that gates the device bridge.
 *
 * <p>The bridge listens on loopback, which is not a UID boundary: any installed
 * app can connect. The token lives in {@code $HOME/.jawn/device.token} (mode
 * 600) and is compared in constant time. An empty or malformed expected token
 * never matches, so a failed token setup cannot turn the bridge open.
 *
 * <p>Pure Java, exercised by {@code JawnBridgeTokenTest}.
 */
final class JawnBridgeToken {

    private static final Pattern SHAPE = Pattern.compile("^[0-9a-f]{32,128}$");

    private JawnBridgeToken() {
    }

    static boolean valid(String token) {
        return token != null && SHAPE.matcher(token).matches();
    }

    static boolean matches(String expected, String supplied) {
        if (!valid(expected) || supplied == null) { return false; }
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            supplied.getBytes(StandardCharsets.UTF_8));
    }

    /** 16 random bytes as 32 lower-case hex characters. */
    static String randomHex(SecureRandom random) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        StringBuilder out = new StringBuilder(32);
        for (byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }
}
