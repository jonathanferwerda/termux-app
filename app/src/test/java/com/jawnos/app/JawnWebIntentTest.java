package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The pure gate helpers the web engine's Java shell uses (JawnWebIntent):
 * house-only notice destinations, unit-separator argument joining and
 * splitting, density in ten-thousandths, lifecycle codes and the Back result.
 * Plain JVM: no Android types.
 */
public class JawnWebIntentTest {

    @Test public void houseDestinationKeepsOnlyManagerPaths() {
        assertTrue(JawnWebIntent.houseDestination("/manager"));
        assertTrue(JawnWebIntent.houseDestination("/manager/mail"));
        assertTrue(JawnWebIntent.houseDestination("/manager?app=mail"));
        assertTrue(JawnWebIntent.houseDestination("  /manager/clock  "));
        assertFalse(JawnWebIntent.houseDestination("https://evil.example/manager"));
        assertFalse(JawnWebIntent.houseDestination("https://house.example.test/manager"));
        assertFalse(JawnWebIntent.houseDestination("javascript:alert(1)"));
        assertFalse(JawnWebIntent.houseDestination("/manager/../etc/passwd"));
        assertFalse(JawnWebIntent.houseDestination("/manager/mail\nX"));
        assertFalse(JawnWebIntent.houseDestination(""));
        assertFalse(JawnWebIntent.houseDestination(null));
    }

    @Test public void picksJoinWithTheUnitSeparatorAndSplitBack() {
        String joined = JawnWebIntent.joinPicks(Arrays.asList("a.png", "b pdf.txt"));
        assertEquals("a.png\u001fb pdf.txt", joined);
        List<String> back = JawnWebIntent.splitArgs(joined);
        assertEquals(Arrays.asList("a.png", "b pdf.txt"), back);
        assertEquals("", JawnWebIntent.joinPicks(new ArrayList<>()));
        assertEquals("", JawnWebIntent.joinPicks(null));
        assertEquals(Arrays.asList("one"), JawnWebIntent.splitArgs("one"));
        assertTrue(JawnWebIntent.splitArgs("").isEmpty());
        assertTrue(JawnWebIntent.splitArgs(null).isEmpty());
        // A name that itself carries the separator is neutralized.
        assertEquals("a b", JawnWebIntent.joinPicks(Arrays.asList("a\u001fb")));
    }

    @Test public void densityIsTenThousandthsAndClamped() {
        assertEquals(10000, JawnWebIntent.densityE4(1.0f));
        assertEquals(26250, JawnWebIntent.densityE4(2.625f));
        assertEquals(30000, JawnWebIntent.densityE4(3.0f));
        assertEquals(10000, JawnWebIntent.densityE4(0f));
        assertEquals(10000, JawnWebIntent.densityE4(Float.NaN));
        assertEquals(10000, JawnWebIntent.densityE4(Float.POSITIVE_INFINITY));
    }

    @Test public void lifecycleCodesAndBackResultsMapCleanly() {
        assertEquals(0, JawnWebIntent.lifecycleEvent(false, false, false));
        assertEquals(1, JawnWebIntent.lifecycleEvent(true, false, false));
        assertEquals(2, JawnWebIntent.lifecycleEvent(false, true, false));
        assertEquals(3, JawnWebIntent.lifecycleEvent(false, false, true));
        // destroyed outranks stopped, which outranks resumed.
        assertEquals(3, JawnWebIntent.lifecycleEvent(true, true, true));

        assertTrue(JawnWebIntent.backShouldExit(0));
        assertFalse(JawnWebIntent.backShouldExit(1));
        assertFalse(JawnWebIntent.backShouldExit(2));
        assertFalse(JawnWebIntent.backShouldExit(3));
        assertTrue(JawnWebIntent.backHidKeyboard(1));
        assertFalse(JawnWebIntent.backHidKeyboard(0));
    }
}
