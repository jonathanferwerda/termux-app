package com.jawnos.app;

/**
 * Where the chirp listener's next slot falls, on a plain JVM.
 *
 * <p>A burst starts on a 2-second boundary ({@code nowMs / 2000}, the same
 * 16-bit ring the frame's {@code slot} field uses). One window is the lead
 * plus exactly one slot, so it ends on the next boundary:
 *
 * <pre>
 *   boundary - 100 ms     boundary                  boundary + 2 s
 *   |---------------------|--------------------------|
 *   lead                  the burst                  the next boundary
 * </pre>
 *
 * <p>Consecutive windows are aimed at consecutive boundaries, so they overlap
 * by the lead: the tail of one window is the lead of the next, and the
 * listener hears every slot rather than every other one.
 *
 * <p>Nothing here touches an Android API, so {@code JawnChirpSlotsTest} runs
 * on a plain JVM and pins the boundary, the lead and the window length.
 */
final class JawnChirpSlots {

    /** One slot: the rendezvous every burst starts on. */
    static final long SLOT_MS = JawnChirpFrame.SLOT_MS;
    /** Recorded before the boundary, so a late ADC start is not a lost burst. */
    static final int LEAD_MS = 100;
    /** What one capture holds: the lead and exactly one slot, ending on the next boundary. */
    static final int WINDOW_MS = LEAD_MS + (int) SLOT_MS;
    /** How far past the window start a burst may begin and still be found. */
    static final int SCAN_MS = 400;

    private JawnChirpSlots() { }

    /** The slot a wall-clock time falls in, on the frame's 16-bit ring. */
    static int slotNumber(long nowMs) {
        return (int) (Math.floorDiv(nowMs, SLOT_MS) & 0xFFFF);
    }

    /** The first slot boundary at or after {@code nowMs}: a multiple of 2 s. */
    static long nextBoundary(long nowMs) {
        return Math.floorDiv(nowMs + SLOT_MS - 1, SLOT_MS) * SLOT_MS;
    }

    /**
     * When to open the recorder: {@link #LEAD_MS} before the next boundary, or
     * now when the listener woke inside that lead. Never in the past.
     */
    static long windowStart(long nowMs) {
        return Math.max(nowMs, nextBoundary(nowMs) - LEAD_MS);
    }

    /** How long to sleep before the window starts; zero means right now. */
    static long waitMs(long nowMs) {
        return windowStart(nowMs) - nowMs;
    }

    /** The slot a window beginning at {@code startMs} listens for. */
    static int windowSlot(long startMs) {
        return slotNumber(nextBoundary(startMs));
    }

    /** How many mono samples one window is at this sample rate. */
    static int windowSamples(int rate) {
        return (int) ((long) rate * WINDOW_MS / 1000);
    }

    /** How many samples of one window the next window already holds. */
    static int leadSamples(int rate) {
        return (int) ((long) rate * LEAD_MS / 1000);
    }

    /** True while {@code nowMs} is still inside the window that began at startMs. */
    static boolean inside(long startMs, long nowMs) {
        return nowMs >= startMs && nowMs < startMs + WINDOW_MS;
    }
}
