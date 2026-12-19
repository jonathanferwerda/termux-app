package com.jawnos.app;

/**
 * Which MMS rows the bridge hands the house and how each one is read.
 *
 * The shared provider keeps both halves of a conversation: an inbound picture
 * arrives in the inbox and a picture sent through any messaging app sits in
 * the sent box. The house needs both while JawnOS is not the default SMS app,
 * so the row's box decides its direction and, for a sent copy, the recipient
 * rather than the sender names the thread.
 */
public final class JawnMms {
    public static final int BOX_INBOX = 1;
    public static final int BOX_SENT = 2;

    private JawnMms() { }

    public static boolean includedBox(int box) {
        return box == BOX_INBOX || box == BOX_SENT;
    }

    public static String direction(int box) {
        return box == BOX_SENT ? "sent" : "inbox";
    }

    public static String peerNumber(int box, String from, String to) {
        String sender = from == null ? "" : from;
        String recipient = to == null ? "" : to;
        if (box == BOX_SENT && !recipient.isEmpty()) return recipient;
        return sender;
    }
}
