package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The overlay bubble's pure rules: freshness, character staleness, verdicts
 * and whether a polled line may pop. Runs on a plain JVM (scripts/t/sensors.t).
 */
public class JawnCompanionBubbleTest {

    @Test public void freshnessLivesADayAndHonoursNoticeExpiry() {
        double now = 1000000000.0;
        assertTrue("a fresh line shows",
                JawnCompanionBubble.fresh(now - 600000, false, 0, now));
        assertTrue("a minute in the future is still fresh",
                JawnCompanionBubble.fresh(now + 30000, false, 0, now));
        assertFalse("over a day old is history",
                JawnCompanionBubble.fresh(now - 90000000, false, 0, now));
        assertFalse("over a minute in the future is junk",
                JawnCompanionBubble.fresh(now + 3600000, false, 0, now));
        assertTrue("a notice before its expiry is fresh",
                JawnCompanionBubble.fresh(now - 600000, true, now + 600000, now));
        assertFalse("a notice past its expiry is stale",
                JawnCompanionBubble.fresh(now - 600000, true, now - 1, now));
        assertTrue("a junk expiry does not reject the line",
                JawnCompanionBubble.fresh(now - 600000, true, Double.NaN, now));
        assertFalse("no stamp is not fresh",
                JawnCompanionBubble.fresh(Double.NaN, false, 0, now));
    }

    @Test public void onlyAgendaLinesAreStaleUnderANewCharacter() {
        assertTrue(JawnCompanionBubble.characterStale("agenda", "jawn", "froggoli"));
        assertFalse("same character is current",
                JawnCompanionBubble.characterStale("agenda", "jawn", "jawn"));
        assertFalse("notices are not persona lines",
                JawnCompanionBubble.characterStale("notice", "jawn", "froggoli"));
        assertFalse("health hints are not persona lines",
                JawnCompanionBubble.characterStale("rest", "jawn", "froggoli"));
        assertFalse("an unstamped line is current",
                JawnCompanionBubble.characterStale("agenda", "", "froggoli"));
        assertFalse("an unknown current face is current",
                JawnCompanionBubble.characterStale("agenda", "jawn", ""));
    }

    @Test public void verdictsRideRestAndAgendaOnly() {
        assertTrue(JawnCompanionBubble.verdictsFor("rest"));
        assertTrue(JawnCompanionBubble.verdictsFor("agenda"));
        assertFalse(JawnCompanionBubble.verdictsFor("notice"));
        assertFalse(JawnCompanionBubble.verdictsFor("local"));
        assertFalse(JawnCompanionBubble.verdictsFor(null));
    }

    @Test public void anAtLoadLineStaysHeldButTheNextOnePops() {
        assertFalse("first poll is only the baseline",
                JawnCompanionBubble.shouldShowPolled("a", "hello", true, false,
                        false, "", "", "", false, false));
        assertFalse("the baseline id never pops unsolicited",
                JawnCompanionBubble.shouldShowPolled("a", "hello", true, false,
                        true, "a", "", "", false, false));
        assertTrue("a later line pops",
                JawnCompanionBubble.shouldShowPolled("b", "hello", true, false,
                        true, "a", "", "", false, false));
        assertFalse("empty id never pops",
                JawnCompanionBubble.shouldShowPolled("", "hello", true, false,
                        true, "a", "", "", false, false));
        assertFalse("empty text never pops",
                JawnCompanionBubble.shouldShowPolled("b", "", true, false,
                        true, "a", "", "", false, false));
    }

    @Test public void aDismissedShownOrStaleLineDoesNotResurrect() {
        assertFalse("dismissed stays down",
                JawnCompanionBubble.shouldShowPolled("b", "notice", true, false,
                        true, "a", "b", "", false, false));
        assertFalse("already showing the same line",
                JawnCompanionBubble.shouldShowPolled("b", "notice", true, false,
                        true, "a", "", "b", true, false));
        assertTrue("same line after its bubble closed may pop again",
                JawnCompanionBubble.shouldShowPolled("b", "notice", true, false,
                        true, "a", "", "b", false, false));
        assertFalse("engaged chat is never interrupted",
                JawnCompanionBubble.shouldShowPolled("b", "notice", true, false,
                        true, "a", "", "", true, true));
        assertFalse("stale line is not shown",
                JawnCompanionBubble.shouldShowPolled("b", "hello", true, true,
                        true, "a", "", "", false, false));
        assertFalse("old line is not shown",
                JawnCompanionBubble.shouldShowPolled("b", "hello", false, false,
                        true, "a", "", "", false, false));
    }

    @Test public void bubbleContentFitsBetweenTopAndKeyboard() {
        assertEquals("the full glass is the cap with no keyboard",
                800, JawnCompanionBubble.bubbleMaxContent(40, 840, 120));
        assertEquals("the keyboard top caps the bubble",
                500, JawnCompanionBubble.bubbleMaxContent(40, 540, 120));
        assertEquals("a tiny glass keeps the minimum",
                120, JawnCompanionBubble.bubbleMaxContent(40, 80, 120));
    }

    @Test public void anchoredBubbleTakesTheSearchStrip() {
        assertEquals("full width between equal margins",
                1080, JawnCompanionBubble.bubbleAnchoredWidth(1080, 0));
        assertEquals("side margins come off both edges",
                1060, JawnCompanionBubble.bubbleAnchoredWidth(1080, 10));
        assertEquals("a tiny width keeps one pixel",
                1, JawnCompanionBubble.bubbleAnchoredWidth(5, 10));
        assertEquals("the foot rests on the keyboard top",
                1280, JawnCompanionBubble.bubbleAnchoredTop(1400, 120, 48));
        assertEquals("a tall bubble keeps the glass top margin",
                48, JawnCompanionBubble.bubbleAnchoredTop(140, 120, 48));
    }

    @Test public void pollCadenceIsFastOnlyWhileABubbleIsUp() {
        assertEquals(5000L, JawnCompanionBubble.pollDelayMs(true));
        assertEquals(60000L, JawnCompanionBubble.pollDelayMs(false));
    }

    @Test public void aQuickThrowTogglesTheNativePanel() {
        assertTrue("a quick long drag is a fling",
                JawnCompanionBubble.isFling(120f, 200L, 80f));
        assertFalse("a slower drag is a placement",
                JawnCompanionBubble.isFling(120f, 300L, 80f));
        assertFalse("a 500 ms drag is a placement",
                JawnCompanionBubble.isFling(120f, 600L, 80f));
        assertFalse("a small nudge is not a fling",
                JawnCompanionBubble.isFling(40f, 200L, 80f));
        assertFalse("no threshold never flings",
                JawnCompanionBubble.isFling(120f, 200L, 0f));
    }

    @Test public void panelStopsOnTerminalOrProvedActions() {
        assertTrue("staged write stops",
                JawnCompanionBubble.panelStop("create", false, true, false, true, false, false, false));
        assertTrue("verified write stops",
                JawnCompanionBubble.panelStop("app", false, true, false, false, true, false, false));
        assertTrue("met page expectation stops",
                JawnCompanionBubble.panelStop("page", true, true, true, false, false, false, false));
        assertFalse("a page press with no expectation continues",
                JawnCompanionBubble.panelStop("page", false, true, true, false, false, false, false));
        assertTrue("a terminal read stops",
                JawnCompanionBubble.panelStop("weather", false, true, false, false, false, true, false));
        assertTrue("a final intent stops",
                JawnCompanionBubble.panelStop("open_app", false, true, false, false, false, false, true));
        assertFalse("an ordinary step continues",
                JawnCompanionBubble.panelStop("volume", false, true, false, false, false, false, false));
        assertFalse("a failed terminal read does not stop as success",
                JawnCompanionBubble.panelStop("weather", false, false, false, false, false, true, false));
    }
}
