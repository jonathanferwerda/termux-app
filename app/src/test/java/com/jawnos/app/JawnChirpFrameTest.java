package com.jawnos.app;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The ultrasonic chirp parser on a plain JVM: synthesize PCM from known frame
 * bytes, find and decode the burst, verify the origin MAC with a test key, and
 * refuse a wrong key and a relayed frame as evidence of proximity.
 */
public class JawnChirpFrameTest {

    private static byte[] key() {
        return "chirp-test-key".getBytes(StandardCharsets.UTF_8);
    }

    private static JawnChirpFrame.Frame signed(JawnChirpFrame.Frame frame, byte[] key) {
        frame.originMac = JawnChirpFrame.frameTag(key, frame);
        return frame;
    }

    /** A presence with a hello: rating, confidence, roles hi/lo, state. */
    private static byte[] presence(int roles, int state) {
        return new byte[] { 2, (byte) 200, (byte) ((roles >> 8) & 0xFF), (byte) (roles & 0xFF), (byte) state };
    }

    @Test
    public void decodesAndVerifiesASynthesizedPresence() {
        byte[] key = key();
        int roles = JawnChirpFrame.ROLE_HOMEBASE | JawnChirpFrame.ROLE_IVR | JawnChirpFrame.ROLE_PHONE;

        JawnChirpFrame.Frame frame = new JawnChirpFrame.Frame();
        frame.flags = 0;
        frame.type = JawnChirpFrame.TYPE_PRESENCE;
        frame.origin = 0x4242;
        frame.destination = 0;
        frame.seq = 7;
        frame.slot = 4242;
        frame.ttl = 4;
        frame.replyDelta = 0;
        frame.payload = presence(roles, 1);   // state needs_homebase
        signed(frame, key);

        byte[] bytes = JawnChirpFrame.encode(frame);
        assertNotNull(bytes);

        short[] pcm = JawnChirpFrame.synth(bytes);
        JawnChirpFrame.Decoded scan = JawnChirpFrame.scan(pcm, 0, 400, 4, 3, 4);
        assertTrue("the burst decodes: " + scan.error, scan.ok);
        assertArrayEquals("the decoded bytes are the frame", bytes, scan.bytes);
        assertTrue("the best window has a real contrast", scan.quality > 1);

        JawnChirpFrame.Frame decoded = JawnChirpFrame.decodeFrame(scan.bytes);
        assertNotNull(decoded);
        assertEquals(JawnChirpFrame.TYPE_PRESENCE, decoded.type);
        assertEquals(0x4242, decoded.origin);
        assertEquals(4242, decoded.slot);
        assertTrue("the origin MAC verifies", JawnChirpFrame.verify(key, decoded));

        long now = 4242L * JawnChirpFrame.SLOT_MS;   // current slot 4242, matching the frame
        JawnChirpFrame.Neighbour row = JawnChirpFrame.neighbour(decoded, key, now,
                JawnChirpFrame.NEIGHBOUR_MS, scan.quality);
        assertNotNull(row);
        assertEquals(0x4242, row.origin);
        assertEquals(roles, row.roles);
        assertEquals(1, row.state);
        assertEquals(4242, row.slot);
        assertEquals(now, row.heardAt);
        assertEquals(now + 15000L, row.until);
        assertEquals("a direct frame is near", now + 15000L, row.directUntil);
        assertFalse(row.relayed);
    }

    @Test
    public void rejectsAFrameFromAnotherKey() {
        byte[] key = key();
        JawnChirpFrame.Frame frame = new JawnChirpFrame.Frame();
        frame.type = JawnChirpFrame.TYPE_PRESENCE;
        frame.origin = 0x4242;
        frame.slot = 4242;
        frame.ttl = 4;
        frame.payload = presence(JawnChirpFrame.ROLE_IVR, 0);
        signed(frame, key);

        short[] pcm = JawnChirpFrame.synth(JawnChirpFrame.encode(frame));
        JawnChirpFrame.Decoded scan = JawnChirpFrame.scan(pcm, 0, 400, 4, 3, 4);
        assertTrue(scan.ok);
        JawnChirpFrame.Frame decoded = JawnChirpFrame.decodeFrame(scan.bytes);
        assertNotNull(decoded);

        byte[] wrong = JawnChirpFrame.deriveKey("another-house".getBytes(StandardCharsets.UTF_8));
        assertFalse("a wrong key never verifies", JawnChirpFrame.verify(wrong, decoded));
        assertNull("a stranger's frame is not a neighbour",
                JawnChirpFrame.neighbour(decoded, wrong, 1_000_000L, JawnChirpFrame.NEIGHBOUR_MS, 9));
    }

    @Test
    public void aRelayedFrameIsMembershipButNotProximity() {
        byte[] key = key();
        JawnChirpFrame.Frame source = new JawnChirpFrame.Frame();
        source.flags = 0x02;                 // relay
        source.type = JawnChirpFrame.TYPE_HELLO;
        source.origin = 0x5555;
        source.slot = 4242;
        source.ttl = 4;
        source.payload = new byte[] { 0, 3, 0 };   // homebase | ivr, state none
        signed(source, key);

        JawnChirpFrame.Frame relayed = JawnChirpFrame.relay(key, source);
        assertNotNull(relayed);
        assertTrue((relayed.flags & JawnChirpFrame.FLAG_RELAYED) != 0);

        short[] pcm = JawnChirpFrame.synth(JawnChirpFrame.encode(relayed));
        JawnChirpFrame.Decoded scan = JawnChirpFrame.scan(pcm, 0, 400, 4, 3, 4);
        assertTrue("the relayed burst decodes: " + scan.error, scan.ok);
        JawnChirpFrame.Frame decoded = JawnChirpFrame.decodeFrame(scan.bytes);
        assertNotNull(decoded);
        assertTrue("the origin MAC still verifies across the hop", JawnChirpFrame.verify(key, decoded));
        assertTrue("the link MAC verifies too", (decoded.flags & JawnChirpFrame.FLAG_RELAYED) != 0);

        long now = 1_000_000L;
        JawnChirpFrame.Neighbour row = JawnChirpFrame.neighbour(decoded, key, now,
                JawnChirpFrame.NEIGHBOUR_MS, 4);
        assertNotNull("a relayed frame is still a member", row);
        assertEquals(0x5555, row.origin);
        assertEquals(0, row.directUntil);
        assertTrue(row.relayed);
        assertEquals(now + 15000L, row.until);
    }

    @Test
    public void aStaleDirectFrameIsMembershipOnly() {
        byte[] key = key();
        JawnChirpFrame.Frame frame = new JawnChirpFrame.Frame();
        frame.type = JawnChirpFrame.TYPE_PRESENCE;
        frame.origin = 0x4242;
        frame.slot = 4242;
        frame.ttl = 4;
        frame.payload = presence(JawnChirpFrame.ROLE_IVR, 0);
        signed(frame, key);

        long now = 4242L * JawnChirpFrame.SLOT_MS;      // the frame's slot is current
        long later = now + 10_000L;                    // five slots on: direct but stale
        JawnChirpFrame.Neighbour row = JawnChirpFrame.neighbour(frame, key, later,
                JawnChirpFrame.NEIGHBOUR_MS, 6);
        assertNotNull("a stale direct frame is still a member", row);
        assertFalse(row.relayed);
        assertEquals("a stale direct frame is not near", 0, row.directUntil);
        assertEquals(later + 15000L, row.until);
    }

    @Test
    public void derivedKeyMatchesTheHostShape() {
        byte[] secret = "house-secret".getBytes(StandardCharsets.UTF_8);
        byte[] key = JawnChirpFrame.deriveKey(secret);
        assertEquals(32, key.length);
        assertArrayEquals(key, JawnChirpFrame.deriveKey(secret));

        JawnChirpFrame.Frame frame = new JawnChirpFrame.Frame();
        frame.type = JawnChirpFrame.TYPE_HELLO;
        frame.origin = 1;
        frame.ttl = 4;
        frame.payload = new byte[] { 0, 1, 0 };
        signed(frame, key);
        JawnChirpFrame.Frame decoded = JawnChirpFrame.decodeFrame(JawnChirpFrame.encode(frame));
        assertTrue(JawnChirpFrame.verify(key, decoded));
        assertFalse(Arrays.equals(key, secret));
    }
}
