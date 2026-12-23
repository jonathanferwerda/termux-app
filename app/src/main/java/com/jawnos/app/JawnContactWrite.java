package com.jawnos.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.RawContacts;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Writes a named number into the phone's own address book for a number the
 * house has just given to a person. A contact already holding that number or
 * that name is reused (the number is added to the named contact when missing);
 * otherwise a local contact is made with the name and a mobile number.
 */
public final class JawnContactWrite {
    private JawnContactWrite() { }

    public static JSONObject save(Context context, String rawName, String rawNumber) {
        String name = cleanName(rawName);
        String number = rawNumber == null ? "" : rawNumber.trim();
        if (name.isEmpty()) return fail("no-name");
        if (number.isEmpty()) return fail("no-number");
        ContentResolver cr = context.getContentResolver();
        try {
            long byNumber = contactIdForNumber(cr, number);
            if (byNumber > 0) {
                JSONObject out = ok("exists");
                putString(out, "contact_id", String.valueOf(byNumber));
                String existing = displayNameFor(cr, byNumber);
                if (!existing.isEmpty()) putString(out, "existing_name", existing);
                return out;
            }
            long byName = contactIdForName(cr, name);
            if (byName > 0) {
                if (contactHasNumber(cr, byName, number)) {
                    JSONObject out = ok("exists");
                    putString(out, "contact_id", String.valueOf(byName));
                    return out;
                }
                long rawId = rawContactFor(cr, byName);
                if (rawId <= 0) return fail("no-raw-contact");
                insertPhone(cr, rawId, number);
                JSONObject out = ok("updated");
                putString(out, "contact_id", String.valueOf(byName));
                return out;
            }
            long rawId = insertRawContact(cr);
            if (rawId <= 0) return fail("could-not-create");
            insertName(cr, rawId, name);
            insertPhone(cr, rawId, number);
            long newId = contactIdForRaw(cr, rawId);
            JSONObject out = ok("created");
            if (newId > 0) putString(out, "contact_id", String.valueOf(newId));
            return out;
        } catch (SecurityException e) {
            return fail("no-permission");
        } catch (Throwable t) {
            String msg = t.getMessage();
            return fail(msg == null || msg.isEmpty() ? "failed" : msg);
        }
    }

    static String cleanName(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("\\s+", " ");
    }

    static String normName(String raw) {
        return cleanName(raw).toLowerCase(Locale.ROOT);
    }

    static String normPhone(String raw) {
        if (raw == null) return "";
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() >= 10) return digits.substring(digits.length() - 10);
        return digits;
    }

    private static long contactIdForNumber(ContentResolver cr, String number) {
        Cursor c = null;
        try {
            Uri lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
            c = cr.query(lookup, new String[]{ ContactsContract.PhoneLookup._ID }, null, null, null);
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } finally {
            if (c != null) c.close();
        }
        String want = normPhone(number);
        if (want.isEmpty()) return -1;
        c = cr.query(Phone.CONTENT_URI,
            new String[]{ Phone.CONTACT_ID, Phone.NUMBER }, null, null, null);
        try {
            if (c == null) return -1;
            while (c.moveToNext()) {
                if (want.equals(normPhone(c.getString(1)))) return c.getLong(0);
            }
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    private static String displayNameFor(ContentResolver cr, long contactId) {
        Cursor c = null;
        try {
            c = cr.query(ContactsContract.Contacts.CONTENT_URI,
                new String[]{ ContactsContract.Contacts.DISPLAY_NAME },
                ContactsContract.Contacts._ID + " = ?",
                new String[]{ String.valueOf(contactId) }, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                return name == null ? "" : name;
            }
            return "";
        } finally {
            if (c != null) c.close();
        }
    }

    private static long contactIdForName(ContentResolver cr, String name) {
        String want = normName(name);
        Cursor c = null;
        try {
            c = cr.query(ContactsContract.Contacts.CONTENT_URI,
                new String[]{ ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME },
                null, null, null);
            if (c == null) return -1;
            while (c.moveToNext()) {
                if (want.equals(normName(c.getString(1)))) return c.getLong(0);
            }
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    private static boolean contactHasNumber(ContentResolver cr, long contactId, String number) {
        String want = normPhone(number);
        if (want.isEmpty()) return false;
        Cursor c = null;
        try {
            c = cr.query(Phone.CONTENT_URI,
                new String[]{ Phone.NUMBER },
                Phone.CONTACT_ID + " = ?",
                new String[]{ String.valueOf(contactId) }, null);
            if (c == null) return false;
            while (c.moveToNext()) {
                if (want.equals(normPhone(c.getString(0)))) return true;
            }
            return false;
        } finally {
            if (c != null) c.close();
        }
    }

    private static long rawContactFor(ContentResolver cr, long contactId) {
        Cursor c = null;
        try {
            c = cr.query(RawContacts.CONTENT_URI,
                new String[]{ RawContacts._ID },
                RawContacts.CONTACT_ID + " = ?",
                new String[]{ String.valueOf(contactId) }, null);
            if (c != null && c.moveToFirst()) return c.getLong(0);
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    private static long contactIdForRaw(ContentResolver cr, long rawId) {
        Cursor c = null;
        try {
            c = cr.query(RawContacts.CONTENT_URI,
                new String[]{ RawContacts.CONTACT_ID },
                RawContacts._ID + " = ?",
                new String[]{ String.valueOf(rawId) }, null);
            if (c != null && c.moveToFirst()) return c.getLong(0);
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    private static long insertRawContact(ContentResolver cr) {
        ContentValues values = new ContentValues();
        values.putNull(RawContacts.ACCOUNT_TYPE);
        values.putNull(RawContacts.ACCOUNT_NAME);
        Uri raw = cr.insert(RawContacts.CONTENT_URI, values);
        if (raw == null) return -1;
        try {
            return ContentUris.parseId(raw);
        } catch (Exception e) {
            return -1;
        }
    }

    private static void insertName(ContentResolver cr, long rawId, String name) {
        ContentValues values = new ContentValues();
        values.put(Data.RAW_CONTACT_ID, rawId);
        values.put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE);
        values.put(StructuredName.DISPLAY_NAME, name);
        cr.insert(Data.CONTENT_URI, values);
    }

    private static void insertPhone(ContentResolver cr, long rawId, String number) {
        ContentValues values = new ContentValues();
        values.put(Data.RAW_CONTACT_ID, rawId);
        values.put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE);
        values.put(Phone.NUMBER, number);
        values.put(Phone.TYPE, Phone.TYPE_MOBILE);
        cr.insert(Data.CONTENT_URI, values);
    }

    private static void putString(JSONObject o, String key, String value) {
        try { o.put(key, value); } catch (Exception ignored) { }
    }

    private static JSONObject ok(String action) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("action", action);
        } catch (Exception ignored) { }
        return o;
    }

    private static JSONObject fail(String error) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", error);
        } catch (Exception ignored) { }
        return o;
    }
}
