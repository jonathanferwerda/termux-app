package com.jawnos.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONObject;

/**
 * The house badge as an NFC card: this phone is tapped on a reader instead of
 * carrying a fob.
 *
 * The service answers only the app's own non-payment AID
 * ({@code F04A41574E4F5301}, declared in {@code res/xml/jawn_aid.xml} with the
 * {@code other} category). It is not a payment card and never claims a payment
 * AID: a non-payment custom AID routes straight to this app, while a payment
 * AID is routed by Android to whichever payment service the person chose, so
 * the badge and a wallet can coexist.
 *
 * The card lives in SharedPreferences {@code jawn_nfc_hce} under {@code card}
 * as {@code {id, label, token}}. No token means no card: the service answers
 * {@code 6A88} rather than inventing bytes. A token that is even-length hex is
 * sent as those bytes; any other token is sent as its UTF-8 bytes (a reader
 * that shows the token as text wants the latter).
 *
 * APDU payloads and the token are never logged.
 */
public class JawnHceService extends HostApduService {

    private static final String LOG_TAG = "JawnHceService";

    /** The AID this app registers: "JawnOS" plus a version byte. */
    static final byte[] AID = {
        (byte) 0xF0, (byte) 0x4A, (byte) 0x41, (byte) 0x57,
        (byte) 0x4E, (byte) 0x4F, (byte) 0x53, (byte) 0x01
    };

    static final String PREFS = "jawn_nfc_hce";
    static final String CARD = "card";

    private static final int CLA_PROPRIETARY = 0x80;
    private static final int INS_SELECT = 0xA4;
    private static final int INS_GET_DATA = 0xCA;

    private static final byte[] SW_OK = { (byte) 0x90, (byte) 0x00 };
    private static final byte[] SW_WRONG_LENGTH = { (byte) 0x67, (byte) 0x00 };
    private static final byte[] SW_CONDITIONS = { (byte) 0x69, (byte) 0x85 };
    private static final byte[] SW_WRONG_DATA = { (byte) 0x6A, (byte) 0x80 };
    private static final byte[] SW_FILE_NOT_FOUND = { (byte) 0x6A, (byte) 0x82 };
    private static final byte[] SW_WRONG_P1P2 = { (byte) 0x6A, (byte) 0x86 };
    private static final byte[] SW_NOT_FOUND = { (byte) 0x6A, (byte) 0x88 };
    private static final byte[] SW_INS_NOT_SUPPORTED = { (byte) 0x6D, (byte) 0x00 };
    private static final byte[] SW_UNKNOWN = { (byte) 0x6F, (byte) 0x00 };

    /** The AID selected in this session, or null before a successful SELECT. */
    private volatile byte[] selectedAid;

    // ---- card storage (shared with DeviceService's nfc.card_* verbs) ----

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The stored card, or null when there is none. Contains the token. */
    static JSONObject readCard(Context context) {
        try {
            String raw = prefs(context).getString(CARD, "");
            if (raw == null || raw.isEmpty()) return null;
            return new JSONObject(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The card without its token, for status replies. */
    static JSONObject cardSummary(Context context) {
        JSONObject out = new JSONObject();
        try {
            JSONObject card = readCard(context);
            String token = card == null ? "" : card.optString("token", "");
            out.put("id", card == null ? "" : card.optString("id", ""));
            out.put("label", card == null ? "" : card.optString("label", ""));
            out.put("has_token", !token.isEmpty());
        } catch (Throwable t) {
            try {
                out.put("id", "");
                out.put("label", "");
                out.put("has_token", false);
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** Store a card. An empty token stores no secret and leaves the badge off. */
    static JSONObject writeCard(Context context, String id, String label, String token) {
        JSONObject card = new JSONObject();
        try {
            card.put("id", id == null ? "" : id);
            card.put("label", label == null ? "" : label);
            card.put("token", token == null ? "" : token);
            prefs(context).edit().putString(CARD, card.toString()).apply();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "could not store the card", t);
        }
        return cardSummary(context);
    }

    static void clearCard(Context context) {
        prefs(context).edit().remove(CARD).apply();
    }

    // ---- HostApduService ----

    @Override
    public byte[] processCommandApdu(byte[] apdu, Bundle extras) {
        if (apdu == null || apdu.length < 4) return SW_WRONG_LENGTH;
        int cla = apdu[0] & 0xFF;
        int ins = apdu[1] & 0xFF;
        int p1 = apdu[2] & 0xFF;
        try {
            if (ins == INS_SELECT) {
                // SELECT by AID: 00 A4 04 00 Lc <AID> [Le].
                if (p1 != 0x04) return SW_WRONG_P1P2;
                if (apdu.length < 5) return SW_WRONG_LENGTH;
                int lc = apdu[4] & 0xFF;
                if (lc == 0 || apdu.length < 5 + lc) return SW_WRONG_LENGTH;
                if (!aidMatches(apdu, 5, lc)) {
                    selectedAid = null;
                    return SW_FILE_NOT_FOUND;
                }
                selectedAid = AID;
                return SW_OK;
            }
            if (ins == INS_GET_DATA) {
                // GET DATA: 80 CA P1 P2. Our only object is the badge token and
                // it is readable only after this AID was selected.
                if (cla != CLA_PROPRIETARY) return SW_INS_NOT_SUPPORTED;
                if (selectedAid == null) return SW_CONDITIONS;
                JSONObject card = readCard(this);
                String token = card == null ? "" : card.optString("token", "");
                if (token.isEmpty()) return SW_NOT_FOUND;
                byte[] payload = tokenBytes(token);
                if (payload == null || payload.length == 0) return SW_NOT_FOUND;
                if (payload.length > 253) return SW_WRONG_DATA;
                byte[] reply = new byte[payload.length + SW_OK.length];
                System.arraycopy(payload, 0, reply, 0, payload.length);
                System.arraycopy(SW_OK, 0, reply, payload.length, SW_OK.length);
                return reply;
            }
            return SW_INS_NOT_SUPPORTED;
        } catch (Throwable t) {
            // Never put the APDU or token into the log.
            Log.w(LOG_TAG, "APDU could not be answered");
            return SW_UNKNOWN;
        }
    }

    @Override
    public void onDeactivated(int reason) {
        selectedAid = null;
    }

    /** Exact AID, or the AID followed by reader-specific suffix bytes. */
    private static boolean aidMatches(byte[] apdu, int offset, int length) {
        if (length < AID.length) return false;
        for (int i = 0; i < AID.length; i++) {
            if (apdu[offset + i] != AID[i]) return false;
        }
        return true;
    }

    /** Hex tokens travel as bytes; anything else as its UTF-8 text. */
    private static byte[] tokenBytes(String token) {
        String trimmed = token.trim();
        if (!trimmed.isEmpty() && trimmed.length() % 2 == 0 && isHex(trimmed)) {
            byte[] out = new byte[trimmed.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(trimmed.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }
        try {
            return trimmed.getBytes("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }
}
