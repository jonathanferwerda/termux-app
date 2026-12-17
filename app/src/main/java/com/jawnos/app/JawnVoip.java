package com.jawnos.app;

import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.util.Log;

import org.json.JSONObject;

import java.util.Locale;

/**
 * The house's calling account: a self-managed PhoneAccount Telecom routes like
 * any other call.
 *
 * Self-managed means the app, not a carrier, carries the call. Registering the
 * account is what lets a house call reach the dialer, Bluetooth, the car and
 * the call log; the address the call shows is the one the house passes in.
 *
 * The account is never forced on the person. Registration only makes it
 * available - incoming calls are gated by Telecom's own user setting
 * (isIncomingCallPermitted), so a fresh account that has not been allowed yet
 * answers with a sentence telling the person where to allow it once instead of
 * ringing behind their back. Voip.register does not set the account as the
 * default outgoing account either; that is the person's choice in Settings.
 *
 * There is no media transport yet; see JawnConnection.
 */
public final class JawnVoip {

    private static final String LOG_TAG = "JawnVoip";

    /** Stable id: re-registering keeps the same account instead of piling up. */
    public static final String ACCOUNT_ID = "jawnos-house";
    public static final String LABEL = "House calls";

    /** Where the person allows the account once, named the way Settings is. */
    private static final String ALLOW_HINT =
            "allow the house account once in Settings > Calls > Calling accounts";

    /**
     * Refusals voip.call reports as ok:false. They are stable strings because
     * the house may branch on them, and they never carry a number.
     */
    public static final String ERR_NOT_SELF_MANAGED = "not_self_managed";
    public static final String ERR_CONFIRM_REQUIRED = "confirm_required";
    /** An unexpected Telecom failure while placing: still never a success. */
    public static final String ERR_CALL_FAILED = "call_failed";

    /** The last thing Telecom refused, as a sentence with no number in it. */
    private static volatile String lastEvent = "";

    private JawnVoip() { }

    // ---- the account ------------------------------------------------------

    private static TelecomManager telecom(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        try {
            return (TelecomManager) context.getSystemService(Context.TELECOM_SERVICE);
        }
        catch (Throwable t) {
            return null;
        }
    }

    public static PhoneAccountHandle handle(Context context) {
        return new PhoneAccountHandle(
                new ComponentName(context.getPackageName(), JawnConnectionService.class.getName()),
                ACCOUNT_ID);
    }

    /** A sentence for voip.status after a failed connection-service callback. */
    static void note(String event) {
        lastEvent = event == null ? "" : event;
    }

    /**
     * Build and register the account. Safe to call again: the platform keeps
     * one account per handle, and an already-registered account is left as it
     * is (the person may have allowed or refused it since).
     */
    public static JSONObject register(Context context) {
        JSONObject out = new JSONObject();
        try {
            TelecomManager telecom = telecom(context);
            if (telecom == null) {
                return sentence(out, false,
                        "This phone has no Telecom service, so house calls cannot appear in the dialer.");
            }
            PhoneAccountHandle handle = handle(context);
            // An account left by an older build could be a plain one; only a
            // self-managed account is usable, so anything else is replaced.
            boolean registered = selfManagedAccount(telecom, handle) != null;
            if (!registered) {
                Bundle extras = new Bundle();
                // The house's own calls belong in the call log and in the
                // dialer's in-call screen; without these a self-managed call
                // would exist only inside Telecom.
                extras.putBoolean(PhoneAccount.EXTRA_LOG_SELF_MANAGED_CALLS, true);
                extras.putBoolean(PhoneAccount.EXTRA_ADD_SELF_MANAGED_CALLS_TO_INCALLSERVICE, true);
                extras.putBoolean(PhoneAccount.EXTRA_ALWAYS_USE_VOIP_AUDIO_MODE, true);
                PhoneAccount account = PhoneAccount.builder(handle, LABEL)
                        .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                        .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
                        .setShortDescription("Calls over the house tailnet")
                        .setExtras(extras)
                        .build();
                telecom.registerPhoneAccount(account);
                registered = selfManagedAccount(telecom, handle) != null;
                Log.i(LOG_TAG, "house phone account registered");
            }
            out.put("registered", registered);
            out.put("account", ACCOUNT_ID);
            out.put("label", LABEL);
            out.put("self_managed", true);
            addFacts(out, telecom, handle);
            out.put("calls", JawnConnection.snapshot());
            String text;
            if (!registered) {
                text = "Telecom did not keep the house phone account; this phone may not allow self-managed calls.";
            }
            else if (!incomingPermitted(telecom, handle)) {
                text = "The house phone account is registered, but the phone has not allowed it yet; "
                        + ALLOW_HINT + ".";
            }
            else {
                text = "The house phone account is registered and allowed for incoming calls.";
            }
            return sentence(out, registered, text);
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not register the house phone account (" + t.getClass().getSimpleName() + ")");
            return sentence(out, false,
                    "The house phone account could not be registered; this phone may not allow self-managed calls.");
        }
    }

    // ---- placing, answering, ending --------------------------------------

    /**
     * Place a house call. Outgoing goes through placeCall with our own phone
     * account, which is the supported self-managed path: Telecom binds back to
     * JawnConnectionService, and onCreateOutgoingConnection builds the call.
     * Incoming uses addNewIncomingCall, but only when Telecom already permits
     * it - otherwise the person is asked to allow the account once.
     */
    public static JSONObject call(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            TelecomManager telecom = telecom(context);
            if (telecom == null) {
                return sentence(out, false,
                        "This phone has no Telecom service, so house calls cannot appear in the dialer.");
            }
            String direction = args == null ? "" : args.optString("direction", "").trim().toLowerCase(Locale.US);
            String number = args == null ? "" : args.optString("number", "").trim();
            if (!JawnConnection.DIRECTION_OUTGOING.equals(direction)
                    && !JawnConnection.DIRECTION_INCOMING.equals(direction)) {
                return sentence(out, false,
                        "A house call needs a direction of outgoing or incoming.");
            }
            PhoneAccountHandle handle = handle(context);
            // Same test as the guard below: only a self-managed account counts,
            // so an older plain account is replaced rather than trusted.
            boolean registered = selfManagedAccount(telecom, handle) != null;
            if (!registered) {
                JSONObject made = register(context);
                registered = made.optBoolean("registered", false);
                if (!registered) {
                    if (JawnConnection.DIRECTION_OUTGOING.equals(direction)) {
                        return refuse(out, ERR_NOT_SELF_MANAGED,
                                "The house account could not be registered as a self-managed account,"
                                        + " so nothing was dialed; a carrier call could otherwise have gone out.");
                    }
                    return sentence(out, false,
                            "The house phone account could not be registered, so the dialer has nothing to show.");
                }
            }
            Uri address = number.isEmpty() ? null : Uri.fromParts("tel", number, null);

            if (JawnConnection.DIRECTION_OUTGOING.equals(direction)) {
                // Hard guard, before placeCall: when Telecom does not hold the
                // account as self-managed, placeCall can fall back to the SIM
                // and place a real carrier call. The account object itself is
                // checked, not a remembered flag, and a refusal never touches
                // Telecom at all.
                if (selfManagedAccount(telecom, handle) == null) {
                    return refuse(out, ERR_NOT_SELF_MANAGED,
                            "The house account is not registered as a self-managed phone account,"
                                    + " so nothing was dialed; a carrier call could otherwise have gone out.");
                }
                if (address == null) {
                    return sentence(out, false, "An outgoing house call needs a number.");
                }
                // A live call is never placed on a caller's word alone: the
                // bridge has to confirm this specific call.
                if (!flag(args, "confirm", false)) {
                    return refuse(out, ERR_CONFIRM_REQUIRED,
                            "Placing a real house call needs confirm:true; nothing was dialed.");
                }
                Bundle extras = new Bundle();
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle);
                extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, new Bundle());
                telecom.placeCall(address, extras);
                out.put("placed", true);
                out.put("confirmed", true);
                out.put("direction", JawnConnection.DIRECTION_OUTGOING);
                return sentence(out, true, "The house call is dialing through the dialer.");
            }

            if (!incomingPermitted(telecom, handle)) {
                return sentence(out, false,
                        "The phone has not allowed the house account for incoming calls yet; "
                                + ALLOW_HINT + ".");
            }
            Bundle extras = new Bundle();
            if (address != null) {
                // The address stays in Telecom's request; it is not echoed back.
                extras.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address);
            }
            extras.putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS, new Bundle());
            telecom.addNewIncomingCall(handle, extras);
            out.put("placed", true);
            out.put("direction", JawnConnection.DIRECTION_INCOMING);
            return sentence(out, true, "The house call is ringing in the dialer.");
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not place a house call (" + t.getClass().getSimpleName() + ")");
            return refuse(out, ERR_CALL_FAILED,
                    "The dialer did not take the house call; " + ALLOW_HINT + ".");
        }
    }

    public static JSONObject answer() {
        JSONObject out = new JSONObject();
        try {
            int answered = JawnConnection.answerAll();
            out.put("answered", answered > 0);
            out.put("count", answered);
            String text;
            if (answered == 0) text = "No house call is ringing.";
            else if (answered == 1) text = "Answered the house call.";
            else text = "Answered " + answered + " house calls.";
            return sentence(out, answered > 0, text);
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not answer a house call (" + t.getClass().getSimpleName() + ")");
            return sentence(out, false, "The house call could not be answered.");
        }
    }

    public static JSONObject end() {
        JSONObject out = new JSONObject();
        try {
            int ended = JawnConnection.endAll();
            out.put("ended", ended > 0);
            out.put("count", ended);
            String text;
            if (ended == 0) text = "No house call is up.";
            else if (ended == 1) text = "Ended the house call.";
            else text = "Ended " + ended + " house calls.";
            return sentence(out, ended > 0, text);
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not end a house call (" + t.getClass().getSimpleName() + ")");
            return sentence(out, false, "The house call could not be ended.");
        }
    }

    /**
     * Everything the bridge can know: whether Telecom exists, whether the
     * account is registered and allowed, the user's own outgoing selection and
     * the live calls (state and route only - never the number).
     */
    public static JSONObject status(Context context) {
        JSONObject out = new JSONObject();
        try {
            TelecomManager telecom = telecom(context);
            boolean available = telecom != null;
            boolean registered = false;
            boolean incoming = false;
            boolean outgoing = false;
            boolean selected = false;
            PhoneAccountHandle handle = available ? handle(context) : null;
            if (available && handle != null) {
                // "Registered" here means usable: a plain account is not.
                registered = selfManagedAccount(telecom, handle) != null;
                if (registered) {
                    incoming = incomingPermitted(telecom, handle);
                    try { outgoing = telecom.isOutgoingCallPermitted(handle); }
                    catch (Throwable ignored) { }
                }
                try {
                    PhoneAccountHandle chosen = telecom.getUserSelectedOutgoingPhoneAccount();
                    selected = chosen != null && chosen.equals(handle);
                }
                catch (Throwable ignored) { }
            }
            out.put("available", available);
            out.put("registered", registered);
            out.put("account", ACCOUNT_ID);
            out.put("label", LABEL);
            out.put("self_managed", true);
            out.put("incoming_permitted", incoming);
            out.put("outgoing_permitted", outgoing);
            out.put("user_selected", selected);
            out.put("calls", JawnConnection.snapshot());
            out.put("call_count", JawnConnection.liveCount());
            if (!lastEvent.isEmpty()) out.put("last_event", lastEvent);

            String text;
            int live = JawnConnection.liveCount();
            if (!available) {
                text = "This phone has no Telecom service, so house calls cannot appear in the dialer.";
            }
            else if (!registered) {
                text = "The house calling account is not registered as a self-managed account yet;"
                        + " register it once with voip.register.";
            }
            else if (!incoming) {
                text = "The house calling account is registered but not allowed for incoming calls; "
                        + ALLOW_HINT + ".";
            }
            else if (live == 0) {
                text = "The house calling account is ready; no house call is up.";
            }
            else if (live == 1) {
                text = "The house calling account is ready; 1 house call is up.";
            }
            else {
                text = "The house calling account is ready; " + live + " house calls are up.";
            }
            if (!lastEvent.isEmpty()) text = text + " Last: " + lastEvent;
            return sentence(out, available && registered, text);
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not read house call status (" + t.getClass().getSimpleName() + ")");
            return sentence(out, false, "The house call status could not be read.");
        }
    }

    // ---- facts and words --------------------------------------------------

    private static void addFacts(JSONObject out, TelecomManager telecom, PhoneAccountHandle handle) {
        try {
            out.put("incoming_permitted", incomingPermitted(telecom, handle));
        }
        catch (Throwable ignored) { }
        try {
            out.put("outgoing_permitted", telecom.isOutgoingCallPermitted(handle));
        }
        catch (Throwable ignored) { }
        try {
            PhoneAccountHandle chosen = telecom.getUserSelectedOutgoingPhoneAccount();
            out.put("user_selected", chosen != null && chosen.equals(handle));
        }
        catch (Throwable ignored) { }
    }

    /**
     * The account Telecom actually holds for this handle, and only when it is
     * self-managed. This is the gate in front of placeCall: a null here means
     * Telecom would not keep the call on the app's own account.
     */
    private static PhoneAccount selfManagedAccount(TelecomManager telecom, PhoneAccountHandle handle) {
        try {
            PhoneAccount account = telecom.getPhoneAccount(handle);
            if (account != null && account.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)) {
                return account;
            }
        }
        catch (Throwable ignored) { }
        return null;
    }

    /**
     * Perl sends a boolean as 1/0, and a caller may send true or "true";
     * optBoolean reads only a real JSON boolean, so every flag goes through
     * here - the same rule DeviceService follows.
     */
    private static boolean flag(JSONObject args, String key, boolean fallback) {
        if (args == null || !args.has(key)) return fallback;
        Object value = args.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        if (value instanceof String) {
            String text = ((String) value).trim();
            return "1".equals(text) || "true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text);
        }
        return fallback;
    }

    private static boolean incomingPermitted(TelecomManager telecom, PhoneAccountHandle handle) {
        try {
            return telecom.isIncomingCallPermitted(handle);
        }
        catch (Throwable t) {
            // A phone that cannot answer the question is not a phone to ring on
            // behind the person's back.
            return false;
        }
    }

    /**
     * A refusal the bridge turns into ok:false with a stable code. The
     * sentence still rides along: every verb answers in words, never a throw.
     */
    private static JSONObject refuse(JSONObject out, String code, String text) {
        try {
            out.put("done", false);
            out.put("error", code);
            out.put("sentence", text);
        }
        catch (Throwable ignored) { }
        return out;
    }

    private static JSONObject sentence(JSONObject out, boolean done, String text) {
        try {
            out.put("done", done);
            out.put("sentence", text);
        }
        catch (Throwable ignored) { }
        return out;
    }
}
