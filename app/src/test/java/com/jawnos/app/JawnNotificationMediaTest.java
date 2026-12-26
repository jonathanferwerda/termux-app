package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The media/transport filter keeps browser and social playback controls out of
 * the house while leaving web push, chat and other real notices through. Pure
 * JVM: exercises JawnNotificationMedia.decide only, never the Android extractor
 * (the stub jar throws on platform method calls).
 */
public class JawnNotificationMediaTest {

    @Test public void inlinedPlatformValueIsStable() {
        // Notification.CATEGORY_TRANSPORT is the public API-21 value "transport".
        assertEquals("transport", JawnNotificationMedia.CATEGORY_TRANSPORT);
    }

    @Test public void transportCategoryIsMedia() {
        assertTrue(JawnNotificationMedia.decide("transport", false, null));
        // The platform category is the lowercase literal; an unrelated string
        // is not a transport notice.
        assertFalse(JawnNotificationMedia.decide("TRANSPORT", false, null));
    }

    @Test public void mediaSessionTokenIsMediaEvenWithoutCategory() {
        assertTrue(JawnNotificationMedia.decide(null, true, null));
        assertTrue(JawnNotificationMedia.decide("", true,
            "android.app.Notification$MediaStyle"));
    }

    @Test public void mediaStyleTemplateIsMediaFallback() {
        assertTrue(JawnNotificationMedia.decide(null, false,
            "android.app.Notification$MediaStyle"));
    }

    @Test public void webPushAndMessagesAreNotMedia() {
        // A subscribed website's push notice: no transport category, no session,
        // a normal/message template. This is the case the filter must not cut.
        assertFalse(JawnNotificationMedia.decide(null, false, null));
        // Notification.CATEGORY_MESSAGE is "msg": chat and web-push notices.
        assertFalse(JawnNotificationMedia.decide("msg", false, null));
        assertFalse(JawnNotificationMedia.decide(null, false,
            "android.app.Notification$BigTextStyle"));
        assertFalse(JawnNotificationMedia.decide("msg", false,
            "android.app.Notification$MessagingStyle"));
        // A social app's non-media notice (a post, a friend request, a message)
        // from the same package as its video player still reaches the house.
        assertFalse(JawnNotificationMedia.decide("social", false,
            "android.app.Notification$MessagingStyle"));
    }

    @Test public void emptySignalsAreNotMedia() {
        assertFalse(JawnNotificationMedia.decide("", false, ""));
        assertFalse(JawnNotificationMedia.decide(null, false, ""));
        assertFalse(JawnNotificationMedia.decide("", false, null));
    }
}
