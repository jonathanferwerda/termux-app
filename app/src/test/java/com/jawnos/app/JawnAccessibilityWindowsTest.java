package com.jawnos.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class JawnAccessibilityWindowsTest {
    @Test public void samePackageBelongsToTheApp() {
        assertTrue(JawnAccessibilityWindows.belongsTo("ca.libro.android", "ca.libro.android"));
    }

    @Test public void theOverlayDoesNotBelongToTheApp() {
        assertFalse(JawnAccessibilityWindows.belongsTo("ca.libro.android", "com.jawnos"));
    }

    @Test public void aMissingPackageIsNeverTheApp() {
        assertFalse(JawnAccessibilityWindows.belongsTo("ca.libro.android", ""));
        assertFalse(JawnAccessibilityWindows.belongsTo("ca.libro.android", null));
        assertFalse(JawnAccessibilityWindows.belongsTo("", "ca.libro.android"));
        assertFalse(JawnAccessibilityWindows.belongsTo(null, "ca.libro.android"));
    }

    @Test public void theOverlayTypeIsSkipped() {
        assertTrue(JawnAccessibilityWindows.isOverlay(4, 4));
        assertFalse(JawnAccessibilityWindows.isOverlay(1, 4));
    }
}
