package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.regex.Matcher;

/**
 * The channel-to-filename rule the updater relies on. Pure: it touches only
 * JawnUpdateChannel's static helpers (no platform methods), so it runs on a
 * plain JVM (see scripts/t/sensors.t).
 */
public class JawnUpdateChannelTest {

    @Test
    public void stableChannelReadsOnlyTheStableProduct() {
        assertEquals(JawnUpdateChannel.STABLE_PREFIX, JawnUpdateChannel.prefix("stable"));
        assertTrue(JawnUpdateChannel.pattern("stable")
                .matcher("jawnos-app-1500-0.118.502.apk").matches());
        assertFalse(JawnUpdateChannel.pattern("stable")
                .matcher("jawnos-working-1500-0.118.502.apk").matches());
    }

    @Test
    public void workingChannelReadsOnlyTheWorkingProduct() {
        assertEquals(JawnUpdateChannel.WORKING_PREFIX, JawnUpdateChannel.prefix("working"));
        assertTrue(JawnUpdateChannel.pattern("working")
                .matcher("jawnos-working-1500-0.118.502.apk").matches());
        assertFalse(JawnUpdateChannel.pattern("working")
                .matcher("jawnos-app-1500-0.118.502.apk").matches());
    }

    @Test
    public void unknownChannelFallsBackToStable() {
        assertEquals(JawnUpdateChannel.STABLE_PREFIX, JawnUpdateChannel.prefix(null));
        assertEquals(JawnUpdateChannel.STABLE_PREFIX, JawnUpdateChannel.prefix(""));
        assertEquals(JawnUpdateChannel.STABLE_PREFIX, JawnUpdateChannel.prefix("debug"));
    }

    @Test
    public void patternRejectsOtherNames() {
        assertFalse(JawnUpdateChannel.pattern("stable")
                .matcher("jawnos-app-1500.apk").matches());
        assertFalse(JawnUpdateChannel.pattern("stable")
                .matcher("jawnos-app-x-0.118.502.apk").matches());
        assertFalse(JawnUpdateChannel.pattern("working")
                .matcher("jawnos-working-1500-.apk").matches());
        assertFalse(JawnUpdateChannel.pattern("stable")
                .matcher("random.apk").matches());
    }

    @Test
    public void groupsCarryVersionCodeAndName() {
        Matcher m = JawnUpdateChannel.pattern("working")
                .matcher("jawnos-working-1500-0.118.502.apk");
        assertTrue(m.matches());
        assertEquals("1500", m.group(1));
        assertEquals("0.118.502", m.group(2));
    }
}
