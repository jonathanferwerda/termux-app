package com.jawnos.app;

/**
 * The floating companion bubble's pure rules, mirrors of the WebUI's
 * {@code thejawnBubbleFresh}, {@code thejawnBubbleCharacterStale},
 * {@code thejawnBubblePollDisposition} and the verdict gate.
 *
 * <p>Kept off Android so scripts/t/sensors.t can run it on a plain JVM
 * (see AGENTS.md).
 */
public final class JawnCompanionBubble {

    private JawnCompanionBubble() { }

    /** A server line lives a day from its stamp; a notice also carries its own expiry. */
    public static boolean fresh(double ts, boolean hasUntil, double until, double nowMs) {
        if (Double.isNaN(ts) || Double.isInfinite(ts) || !(nowMs > 0)) { return false; }
        if (hasUntil && !Double.isNaN(until) && !Double.isInfinite(until)
                && until < nowMs) {
            return false;
        }
        return ts >= nowMs - 86400000.0 && ts <= nowMs + 60000.0;
    }

    /**
     * An initiative agenda line was written in the old character's voice;
     * once Shuffle has turned, showing it under the new name would put the
     * last character's words in this one's mouth. Notices stay.
     */
    public static boolean characterStale(String kind, String bubbleCharacter,
            String currentCharacter) {
        if (!"agenda".equals(kind)) { return false; }
        String wrote = bubbleCharacter == null ? "" : bubbleCharacter;
        String now = currentCharacter == null ? "" : currentCharacter;
        return !wrote.isEmpty() && !now.isEmpty() && !wrote.equals(now);
    }

    /** Notices and local words carry no budget verdict to give. */
    public static boolean verdictsFor(String kind) {
        return "rest".equals(kind) || "agenda".equals(kind);
    }

    /**
     * What a successful poll may pop: never the at-load baseline, never an id
     * already dismissed or on show, never stale/old, and never over an engaged
     * chat. The caller stores the baseline on the first successful poll.
     */
    public static boolean shouldShowPolled(String id, String text, boolean fresh,
            boolean stale, boolean baselineSeen, String baselineId,
            String dismissedId, String shownId, boolean bubbleOpen, boolean chatOpen) {
        if (!baselineSeen || !fresh || stale) { return false; }
        String bid = id == null ? "" : id;
        String btext = text == null ? "" : text;
        if (bid.isEmpty() || btext.isEmpty()) { return false; }
        if (bid.equals(baselineId == null ? "" : baselineId)) { return false; }
        if (bid.equals(dismissedId == null ? "" : dismissedId)) { return false; }
        if (bubbleOpen && bid.equals(shownId == null ? "" : shownId)) { return false; }
        if (bubbleOpen && chatOpen) { return false; }
        return true;
    }

    /**
     * The tallest a bubble's content may be: the glass between its top margin
     * and its lower edge (the keyboard's top while it is up), never below a
     * minimum. A bubble that overflows this would be panned by the system to
     * show its focused entry, pushing the top and its action chips off screen.
     */
    public static int bubbleMaxContent(int topMargin, int bottomEdge, int minHeightPx) {
        int min = Math.max(1, minHeightPx);
        return Math.max(min, bottomEdge - topMargin);
    }

    /**
     * The bubble's width while it rides the soft keyboard: the strip across the
     * glass between equal side margins, like the WebUI's lifted search row.
     * Never narrower than one pixel.
     */
    public static int bubbleAnchoredWidth(int usableWidth, int marginPx) {
        int margin = Math.max(0, marginPx);
        return Math.max(1, Math.max(0, usableWidth) - margin * 2);
    }

    /**
     * The anchored bubble's top so its foot rests on the keyboard's top edge,
     * never above the glass's top margin. A bubble taller than the room keeps
     * the top margin rather than climbing off the screen.
     */
    public static int bubbleAnchoredTop(int keyboardTop, int bubbleHeight, int topMargin) {
        int floor = Math.max(0, topMargin);
        return Math.max(floor, keyboardTop - Math.max(0, bubbleHeight));
    }

    /** The WebUI's poll ear: 5s while a bubble is up, otherwise 60s. */
    public static long pollDelayMs(boolean visible) {
        return visible ? 5000L : 60000L;
    }

    /** A quick throw, matching the WebUI and GTK fling: enough travel in under 250 ms. */
    public static boolean isFling(float distancePx, long durationMs, float minPx) {
        return minPx > 0f && distancePx > minPx && durationMs >= 0 && durationMs < 250L;
    }

    /** Whether a native panel's action step ends the turn: held write, proven
     *  write, a met page expectation, a terminal read, or a finalized intent. */
    public static boolean panelStop(String verb, boolean hasExpect, boolean ok,
            boolean changed, boolean staged, boolean verified, boolean terminal,
            boolean finalIntent) {
        if (staged || verified) { return true; }
        if ("page".equals(verb) && hasExpect && ok && changed) { return true; }
        if (terminal && ok) { return true; }
        return finalIntent && ok;
    }
}
