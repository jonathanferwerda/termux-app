package com.jawnos.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The listener's slot arithmetic on a plain JVM: a boundary every 2 s, a
 * 100 ms lead, exactly one slot recorded, consecutive windows meeting on the
 * boundary, and the same 16-bit ring the frame's slot field uses.
 */
public class JawnChirpSlotsTest {

    @Test
    public void boundariesAreEveryTwoSeconds() {
        assertEquals(0L, JawnChirpSlots.nextBoundary(0L));
        assertEquals(2000L, JawnChirpSlots.nextBoundary(1L));
        assertEquals(2000L, JawnChirpSlots.nextBoundary(1999L));
        assertEquals("a boundary is its own next boundary", 2000L,
                JawnChirpSlots.nextBoundary(2000L));
        assertEquals(4000L, JawnChirpSlots.nextBoundary(2001L));
        assertEquals(1_000_000L, JawnChirpSlots.nextBoundary(1_000_000L));
        assertEquals(1_002_000L, JawnChirpSlots.nextBoundary(1_000_001L));
    }

    @Test
    public void theWindowIsTheLeadAndOneSlot() {
        assertEquals(100, JawnChirpSlots.LEAD_MS);
        assertEquals(2100, JawnChirpSlots.WINDOW_MS);
        assertEquals("the window is the lead plus exactly one slot",
                JawnChirpSlots.WINDOW_MS - JawnChirpSlots.LEAD_MS,
                (int) JawnChirpFrame.SLOT_MS);
        assertEquals("2.1 s of 48 kHz mono", 100_800,
                JawnChirpSlots.windowSamples(JawnChirpFrame.RATE));
        assertEquals("100 ms of 48 kHz mono", 4_800,
                JawnChirpSlots.leadSamples(JawnChirpFrame.RATE));
        assertEquals("one slot to read after the carried lead", 96_000,
                JawnChirpSlots.windowSamples(JawnChirpFrame.RATE)
                        - JawnChirpSlots.leadSamples(JawnChirpFrame.RATE));
        assertTrue("the scan window sits inside the capture",
                JawnChirpSlots.SCAN_MS < JawnChirpSlots.WINDOW_MS);
        assertTrue("the burst at the boundary is inside the scan",
                JawnChirpSlots.LEAD_MS < JawnChirpSlots.SCAN_MS);
    }

    @Test
    public void aListenerThatIsEarlyWaitsForTheLead() {
        long now = 1_000_000L;                 // exactly on a boundary
        assertEquals(now, JawnChirpSlots.windowStart(now));
        assertEquals(0L, JawnChirpSlots.waitMs(now));

        long early = now + 100L;              // 1.9 s before the next boundary
        assertEquals(1_001_900L, JawnChirpSlots.windowStart(early));
        assertEquals(1_800L, JawnChirpSlots.waitMs(early));

        assertTrue(JawnChirpSlots.inside(1_001_900L, 1_002_000L));
        assertTrue("the window still holds the end of the slot",
                JawnChirpSlots.inside(1_001_900L, 1_003_999L));
        assertFalse("the window ends on the next boundary",
                JawnChirpSlots.inside(1_001_900L, 1_004_000L));
    }

    @Test
    public void aListenerInsideTheLeadStartsNow() {
        long boundary = 1_002_000L;
        assertEquals(boundary, JawnChirpSlots.windowStart(boundary));
        assertEquals(0L, JawnChirpSlots.waitMs(boundary));

        long inLead = boundary - 50L;         // half the lead already gone
        assertEquals(inLead, JawnChirpSlots.windowStart(inLead));
        assertEquals(0L, JawnChirpSlots.waitMs(inLead));

        // A millisecond after the boundary the burst has begun, so the next
        // window is the following slot, not a partial one.
        assertEquals(1_003_900L, JawnChirpSlots.windowStart(boundary + 1L));
        assertEquals(1_899L, JawnChirpSlots.waitMs(boundary + 1L));
    }

    @Test
    public void consecutiveWindowsMeetOnTheBoundary() {
        long boundary = 1_002_000L;
        long start = boundary - JawnChirpSlots.LEAD_MS;
        assertEquals(start, JawnChirpSlots.windowStart(start));
        assertEquals("the window ends exactly on the next boundary",
                boundary + JawnChirpFrame.SLOT_MS, start + JawnChirpSlots.WINDOW_MS);

        // The next window is aimed at the boundary after that, so it begins a
        // lead before it: the tail this window already holds. Every boundary
        // is therefore heard, with no boundary skipped between windows.
        long nextStart = boundary + JawnChirpFrame.SLOT_MS - JawnChirpSlots.LEAD_MS;
        assertTrue("the next window starts inside this one", nextStart < start + JawnChirpSlots.WINDOW_MS);
        assertEquals("the overlap is exactly the lead", JawnChirpSlots.LEAD_MS,
                (start + JawnChirpSlots.WINDOW_MS) - nextStart);
        assertEquals("and it is a lead before its own boundary",
                JawnChirpSlots.LEAD_MS,
                (boundary + JawnChirpFrame.SLOT_MS) - nextStart);
        assertEquals("so the loop reads on with no wait",
                0L, JawnChirpSlots.waitMs(start + JawnChirpSlots.WINDOW_MS));
    }

    @Test
    public void theWindowNamesTheSlotItListensFor() {
        assertEquals(500, JawnChirpSlots.slotNumber(1_000_000L));
        assertEquals(500, JawnChirpSlots.slotNumber(1_001_999L));
        assertEquals(501, JawnChirpSlots.slotNumber(1_002_000L));
        assertEquals("the ring is 16 bits, like the frame's slot", 0,
                JawnChirpSlots.slotNumber(0x10000L * JawnChirpSlots.SLOT_MS));

        assertEquals(501, JawnChirpSlots.windowSlot(1_001_900L));
        assertEquals(501, JawnChirpSlots.windowSlot(1_001_950L));
        assertEquals(501, JawnChirpSlots.windowSlot(1_002_000L));
        assertEquals(502, JawnChirpSlots.windowSlot(1_003_900L));

        // A window aimed at the slot the frame carries keeps the neighbour
        // row direct: the frame's slot is at distance zero.
        long start = JawnChirpSlots.windowStart(1_001_950L);
        int slot = JawnChirpSlots.windowSlot(start);
        assertEquals(0L, JawnChirpFrame.slotDistance(slot, start + JawnChirpSlots.LEAD_MS));
    }
}
