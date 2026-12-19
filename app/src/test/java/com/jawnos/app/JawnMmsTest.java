package com.jawnos.app;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JawnMmsTest {
    @Test public void readsBothBoxes() {
        assertTrue(JawnMms.includedBox(JawnMms.BOX_INBOX));
        assertTrue(JawnMms.includedBox(JawnMms.BOX_SENT));
        assertFalse(JawnMms.includedBox(3));
    }

    @Test public void boxNamesDirection() {
        assertEquals("inbox", JawnMms.direction(JawnMms.BOX_INBOX));
        assertEquals("sent", JawnMms.direction(JawnMms.BOX_SENT));
    }

    @Test public void sentRowsNameTheRecipient() {
        assertEquals("+15551230000", JawnMms.peerNumber(JawnMms.BOX_SENT, "+15559990000", "+15551230000"));
        assertEquals("+15551230000", JawnMms.peerNumber(JawnMms.BOX_INBOX, "+15551230000", "+15559990000"));
        assertEquals("+15559990000", JawnMms.peerNumber(JawnMms.BOX_SENT, "+15559990000", ""));
        assertEquals("", JawnMms.peerNumber(JawnMms.BOX_SENT, null, null));
    }
}
