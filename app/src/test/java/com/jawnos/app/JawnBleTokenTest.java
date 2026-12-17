package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.SecureRandom;

import org.junit.Test;

/**
 * Pins the BLE bridge token shape and its constant-time comparison. Loopback is
 * not a UID gate, so this token is the only thing that separates jawn from any
 * other app on the phone.
 */
public class JawnBleTokenTest {

    @Test
    public void acceptsLowerHexOfTheRightLength() {
        assertTrue(JawnBleToken.valid("0123456789abcdef0123456789abcdef"));
        assertTrue(JawnBleToken.valid("0123456789abcdef0123456789abcdef"
            + "0123456789abcdef0123456789abcdef"
            + "0123456789abcdef0123456789abcdef"
            + "0123456789abcdef0123456789abcdef"));
    }

    @Test
    public void rejectsEverythingElse() {
        assertFalse(JawnBleToken.valid(null));
        assertFalse(JawnBleToken.valid(""));
        assertFalse(JawnBleToken.valid("0".repeat(31)));
        assertTrue(JawnBleToken.valid("0".repeat(33)));   // still within 32..128
        assertFalse(JawnBleToken.valid("0".repeat(129)));
        assertFalse(JawnBleToken.valid("0123456789ABCDEF0123456789ABCDEF"));  // upper
        assertFalse(JawnBleToken.valid("0123456789abcdef0123456789abcdeg"));  // non-hex
        assertFalse(JawnBleToken.valid("token"));
    }

    @Test
    public void matchingIsExactAndFailsClosed() {
        String t = "0123456789abcdef0123456789abcdef";
        assertTrue(JawnBleToken.matches(t, t));
        assertFalse(JawnBleToken.matches(t, "1123456789abcdef0123456789abcdef"));
        assertFalse(JawnBleToken.matches(t, null));
        assertFalse(JawnBleToken.matches(t, ""));
        assertFalse(JawnBleToken.matches(null, t));
        assertFalse(JawnBleToken.matches("", ""));
    }

    @Test
    public void generatedTokensAreValidAndSelfMatching() {
        String t = JawnBleToken.newToken(new SecureRandom());
        assertEquals(32, t.length());
        assertTrue(JawnBleToken.valid(t));
        assertTrue(JawnBleToken.matches(t, t));
        assertEquals(t.toLowerCase(java.util.Locale.ROOT), t);
    }
}
