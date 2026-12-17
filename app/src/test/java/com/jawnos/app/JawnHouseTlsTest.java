package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pins the pure decisions in {@link JawnHouseTls}: which hosts are loopback,
 * whether a presented leaf is the pinned one, and the diagnostic fingerprint.
 * The Android trust-manager wiring is exercised on-device.
 */
public class JawnHouseTlsTest {

    @Test
    public void loopbackSpellingsAreRecognised() {
        assertTrue(JawnHouseTls.isLoopbackHost("127.0.0.1"));
        assertTrue(JawnHouseTls.isLoopbackHost("localhost"));
        assertTrue(JawnHouseTls.isLoopbackHost("LOCALHOST"));
        assertTrue(JawnHouseTls.isLoopbackHost("::1"));
        assertTrue(JawnHouseTls.isLoopbackHost("[::1]"));
        assertTrue(JawnHouseTls.isLoopbackHost(" 127.0.0.1 "));
    }

    @Test
    public void realHostsAreNotLoopback() {
        assertFalse(JawnHouseTls.isLoopbackHost("house.example"));
        assertFalse(JawnHouseTls.isLoopbackHost("127.0.0.1.example"));
        assertFalse(JawnHouseTls.isLoopbackHost(""));
        assertFalse(JawnHouseTls.isLoopbackHost(null));
    }

    @Test
    public void identicalDerMatches() {
        byte[] a = new byte[] { 1, 2, 3, 4 };
        byte[] b = new byte[] { 1, 2, 3, 4 };
        assertTrue(JawnHouseTls.matchesDer(a, b));
    }

    @Test
    public void differentOrMissingDerDoesNotMatch() {
        assertFalse(JawnHouseTls.matchesDer(new byte[] { 1, 2 }, new byte[] { 1, 3 }));
        assertFalse(JawnHouseTls.matchesDer(new byte[] { 1, 2 }, new byte[] { 1, 2, 3 }));
        assertFalse(JawnHouseTls.matchesDer(null, new byte[] { 1 }));
        assertFalse(JawnHouseTls.matchesDer(new byte[] { 1 }, null));
    }

    @Test
    public void sha256HexIsStable() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            JawnHouseTls.sha256Hex(new byte[0]));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            JawnHouseTls.sha256Hex("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("", JawnHouseTls.sha256Hex(null));
    }
}
