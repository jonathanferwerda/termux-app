package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.SecureRandom;

import org.junit.Test;

/**
 * Pins the device bridge token shape and constant-time comparison. The bridge
 * fails closed: a missing, empty or malformed expected token must never match a
 * caller's missing token.
 */
public class JawnBridgeTokenTest {

    @Test
    public void acceptsLowerHexOfTheRightLength() {
        assertTrue(JawnBridgeToken.valid("0123456789abcdef0123456789abcdef"));
        assertTrue(JawnBridgeToken.valid("0".repeat(128)));
    }

    @Test
    public void rejectsEverythingElse() {
        assertFalse(JawnBridgeToken.valid(null));
        assertFalse(JawnBridgeToken.valid(""));
        assertFalse(JawnBridgeToken.valid("0".repeat(31)));
        assertTrue(JawnBridgeToken.valid("0".repeat(33)));
        assertFalse(JawnBridgeToken.valid("0".repeat(129)));
        assertFalse(JawnBridgeToken.valid("0123456789ABCDEF0123456789ABCDEF"));
        assertFalse(JawnBridgeToken.valid("0123456789abcdef0123456789abcdeg"));
    }

    @Test
    public void matchingIsExactAndFailsClosed() {
        String t = "0123456789abcdef0123456789abcdef";
        assertTrue(JawnBridgeToken.matches(t, t));
        assertFalse(JawnBridgeToken.matches(t, "1123456789abcdef0123456789abcdef"));
        assertFalse(JawnBridgeToken.matches(t, null));
        assertFalse(JawnBridgeToken.matches(t, ""));
        assertFalse(JawnBridgeToken.matches(null, t));
        assertFalse(JawnBridgeToken.matches("", ""));
    }

    @Test
    public void generatedTokensAreValidAndSelfMatching() {
        String t = JawnBridgeToken.randomHex(new SecureRandom());
        assertEquals(32, t.length());
        assertTrue(JawnBridgeToken.valid(t));
        assertTrue(JawnBridgeToken.matches(t, t));
        assertEquals(t.toLowerCase(java.util.Locale.ROOT), t);
    }
}
