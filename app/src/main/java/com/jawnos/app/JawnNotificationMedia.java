package com.jawnos.app;

/**
 * The pure rule for which posted notices the house does not need to record.
 *
 * <p>While a browser or a social/video app plays media it keeps a transport
 * notification in the shade: the Firefox/Chrome media controls, the Facebook or
 * YouTube player, the system media carousel. Android reposts that notice with a
 * fresh posting time on every playback state change, so without a type filter
 * the house ingests a burst of "new" rows and cues a poll for each update (the
 * live table showed Firefox and SystemUI media ids re-ingested dozens of times
 * in a few minutes).
 *
 * <p>The filter is on the notification TYPE, never the package. A subscribed
 * website's push, a chat message or any other real notice from the same
 * browser/app has no transport category and no MediaSession token, so it is
 * still reported; only the playback controls are dropped.
 *
 * <p>Kept free of Android types so scripts/t/sensors.t can unit-test the rule on
 * a plain JVM. The framework extraction (category, session token, template) is
 * {@link JawnNotificationPolicy#isMediaNotification}.
 */
final class JawnNotificationMedia {

    private JawnNotificationMedia() { }

    /**
     * The framework transport category value. Equal to
     * {@code Notification.CATEGORY_TRANSPORT} (API 21), inlined as a literal so
     * the pure JVM test needs no Android stub.
     */
    static final String CATEGORY_TRANSPORT = "transport";

    /**
     * Fragment of the style/template class name the framework writes to
     * {@code Notification.EXTRA_TEMPLATE} for a media (MediaStyle) notice.
     */
    static final String MEDIA_STYLE_TEMPLATE = "MediaStyle";

    /**
     * Decide from the extracted signals alone.
     *
     * @param category   {@code notification.category}, or null
     * @param hasSession extras hold {@code Notification.EXTRA_MEDIA_SESSION}
     *                   (a MediaSession.Token) - the mark of a playback control
     * @param template   {@code Notification.EXTRA_TEMPLATE} string (the style
     *                   class name), or null
     * @return true for a media/transport playback control the house should skip
     */
    static boolean decide(String category, boolean hasSession, String template) {
        if (hasSession) return true;
        if (CATEGORY_TRANSPORT.equals(category)) return true;
        // MediaStyle normally sets the session token too; this is the fallback
        // for an older/odd app that sets the template but no readable token.
        if (template != null && template.contains(MEDIA_STYLE_TEMPLATE)) return true;
        return false;
    }
}
