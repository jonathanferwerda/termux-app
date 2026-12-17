package com.jawnos.app;

import org.junit.Test;

import java.util.UUID;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The UWB address and word helpers, on a plain JVM: no ranging class is
 * touched, so the android.jar stubs are never called.
 *
 * Run: perl scripts/t/uwb.t   (or ./gradlew :app:testDebugUnitTest)
 */
public class JawnUwbSpecTest {

    @Test public void aShortAddressUnderstandsEverySeparator() {
        byte[] expected = { 0x0A, 0x1B };
        assertArrayEquals(expected, JawnUwbSpec.parseAddress("0a1b"));
        assertArrayEquals(expected, JawnUwbSpec.parseAddress("0A:1B"));
        assertArrayEquals(expected, JawnUwbSpec.parseAddress("0a-1b"));
        assertArrayEquals(expected, JawnUwbSpec.parseAddress(" 0a 1b "));
        assertArrayEquals(expected, JawnUwbSpec.parseAddress("0x0a1b"));
    }

    @Test public void anExtendedAddressIsEightBytes() {
        byte[] parsed = JawnUwbSpec.parseAddress("AA-BB-CC-DD-EE-FF-00-11");
        assertEquals(8, parsed.length);
        assertEquals((byte) 0xAA, parsed[0]);
        assertEquals((byte) 0x11, parsed[7]);
    }

    @Test public void anythingElseIsRefused() {
        assertNull("null", JawnUwbSpec.parseAddress(null));
        assertNull("empty", JawnUwbSpec.parseAddress(""));
        assertNull("separators only", JawnUwbSpec.parseAddress("::-"));
        assertNull("odd digits", JawnUwbSpec.parseAddress("123"));
        assertNull("not hex", JawnUwbSpec.parseAddress("GG:11"));
        // Six bytes looks like a BLE address; UWB short/extended only.
        assertNull("six bytes", JawnUwbSpec.parseAddress("AA:BB:CC:DD:EE:FF"));
    }

    @Test public void confidenceWordsMatchThePlatformValues() {
        assertEquals("low", JawnUwbSpec.confidenceName(0));
        assertEquals("medium", JawnUwbSpec.confidenceName(1));
        assertEquals("high", JawnUwbSpec.confidenceName(2));
        assertEquals("unknown", JawnUwbSpec.confidenceName(-1));
        assertEquals("unknown", JawnUwbSpec.confidenceName(9));
    }

    @Test public void aPeerKeepsOneUuidAcrossSessions() {
        byte[] address = JawnUwbSpec.parseAddress("0a:1b");
        UUID first = JawnUwbSpec.peerUuid(address);
        UUID again = JawnUwbSpec.peerUuid(JawnUwbSpec.parseAddress("0A-1B"));
        assertEquals(first, again);
        assertTrue("a different peer is a different device",
                !first.equals(JawnUwbSpec.peerUuid(JawnUwbSpec.parseAddress("0a:1c"))));
    }

    @Test public void distancesAreTwoPlaces() {
        assertEquals(1.23, JawnUwbSpec.round2(1.234), 0.0);
        assertEquals(1.24, JawnUwbSpec.round2(1.235), 0.0);
        assertEquals(-2.5, JawnUwbSpec.round2(-2.5), 0.0);
    }
}
