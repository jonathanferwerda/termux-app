package com.jawnos.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The shared secret that gates the BLE bridge.
 *
 * <p>Loopback TCP has no UID: any installed app can connect to 127.0.0.1:45999.
 * The bridge therefore asks jawn for a token kept in {@code $HOME/.jawn/ble.token}
 * (mode 600, one UID), the same shape the device bridge uses. The token is 16
 * random bytes as lower-case hex.
 *
 * <p>Pure Java so it runs in {@code JawnBleTokenTest} on a plain JVM.
 */
final class JawnBleToken {

    private static final Pattern SHAPE = Pattern.compile("^[0-9a-f]{32,128}$");

    private JawnBleToken() {
    }

    /** True for a token the bridge will accept. */
    static boolean valid(String token) {
        return token != null && SHAPE.matcher(token).matches();
    }

    /** Constant-time comparison; an invalid or missing expected token never matches. */
    static boolean matches(String expected, String supplied) {
        if (!valid(expected) || supplied == null) { return false; }
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            supplied.getBytes(StandardCharsets.UTF_8));
    }

    /** A fresh 32-character token. */
    static String newToken(SecureRandom random) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        StringBuilder out = new StringBuilder(32);
        for (byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }
}
