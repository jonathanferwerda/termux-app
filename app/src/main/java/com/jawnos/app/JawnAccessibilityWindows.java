package com.jawnos.app;

/**
 * Pure window rules for the accessibility capture.
 *
 * The service listens for window events in every app, but the active window at
 * capture time is not always the tracked app: the companion overlay, a
 * keyboard, a system dialog or the launcher can be on top. Capturing that tree
 * under the tracked app's name wrote the overlay's own words ("Listening...",
 * "Ask Jawn...") into Libro's ledger snapshots. Keep the decision here so a
 * plain JVM test can pin it without the Android framework.
 */
public final class JawnAccessibilityWindows {
    private JawnAccessibilityWindows() {}

    /** True when the captured window belongs to the app whose event fired. */
    public static boolean belongsTo(String eventPackage, String windowPackage) {
        return eventPackage != null && !eventPackage.isEmpty()
            && windowPackage != null && eventPackage.equals(windowPackage);
    }

    /** True when this is the accessibility overlay (pass the framework constant). */
    public static boolean isOverlay(int windowType, int overlayType) {
        return windowType == overlayType;
    }
}
