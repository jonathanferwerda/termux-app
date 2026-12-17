package com.jawnos.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.credentials.CredentialManager;
import android.os.Build;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Credential Manager passkeys and StrongBox, for the device bridge
 * (auth.passkey_available / auth.passkey_create / auth.passkey_get /
 * auth.passkey_result / auth.strongbox_available).
 *
 * <p>A passkey flow is an Activity flow: the system's credential selector draws
 * its own UI, so DeviceService starts {@link JawnCredentialActivity} and reads
 * the answer back through the static map below - the shape
 * {@link JawnBridgeAuthActivity} already uses for BiometricPrompt.
 *
 * <p>Passkeys are origin-bound. A caller that supplies the house's origin has
 * it handed to Credential Manager unchanged; a caller that supplies none gets
 * the no-origin form, which binds the credential to this app. This class never
 * invents an origin. No request JSON, response JSON or secret is ever logged
 * here.
 */
public final class JawnPasskeys {

    static final String EXTRA_MODE = "com.jawnos.app.extra.PASSKEY_MODE";
    static final String EXTRA_JSON = "com.jawnos.app.extra.PASSKEY_JSON";
    static final String EXTRA_ORIGIN = "com.jawnos.app.extra.PASSKEY_ORIGIN";
    static final String EXTRA_REQUEST_ID = "com.jawnos.app.extra.PASSKEY_REQUEST_ID";

    static final String MODE_CREATE = "create";
    static final String MODE_GET = "get";

    /** Answers waiting for the bridge; the oldest request is dropped first. */
    private static final int MAX_RESULTS = 32;

    private static final Map<String, JSONObject> RESULTS =
        new LinkedHashMap<String, JSONObject>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                return size() > MAX_RESULTS;
            }
        };

    private JawnPasskeys() {
    }

    /** Credential Manager arrived in Android 14 (API 34). */
    public static boolean available(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 34) { return false; }
        return credentialManager(context) != null;
    }

    /**
     * In its own method so a pre-34 class verifier never has to resolve
     * android.credentials.CredentialManager.
     */
    private static Object credentialManager(Context context) {
        if (Build.VERSION.SDK_INT < 34) { return null; }
        return context.getSystemService(CredentialManager.class);
    }

    /** True when the phone advertises a StrongBox keystore (API 28+). */
    static boolean strongboxAvailable(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 28) { return false; }
        PackageManager pm = context.getPackageManager();
        return pm != null && pm.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
    }

    /**
     * Start the platform selector for a WebAuthn options JSON and return the
     * request id the caller polls with {@link #result(String)}.
     *
     * @param mode  {@link #MODE_CREATE} or {@link #MODE_GET}
     * @param json  the WebAuthn creation/request options JSON
     * @param origin the relying party origin, or null/empty to use the
     *               no-origin form; a supplied origin is passed through as-is
     */
    public static String request(Context context, String mode, String json, String origin) {
        if (context == null) { throw new IllegalArgumentException("no context"); }
        if (!MODE_CREATE.equals(mode) && !MODE_GET.equals(mode)) {
            throw new IllegalArgumentException("mode must be create or get");
        }
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("json required");
        }
        if (!available(context)) { throw new IllegalStateException("unsupported"); }

        String passOrigin = origin == null ? null : origin.trim();
        if (passOrigin != null && passOrigin.isEmpty()) { passOrigin = null; }

        String requestId = UUID.randomUUID().toString();
        JSONObject pending = new JSONObject();
        try {
            pending.put("ok", false);
            pending.put("error", "pending");
        }
        catch (Throwable ignored) { }
        remember(requestId, pending);

        Intent intent = new Intent(context, JawnCredentialActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(EXTRA_MODE, mode);
        intent.putExtra(EXTRA_JSON, json);
        intent.putExtra(EXTRA_ORIGIN, passOrigin);
        intent.putExtra(EXTRA_REQUEST_ID, requestId);
        try {
            context.startActivity(intent);
        }
        catch (RuntimeException e) {
            forget(requestId);
            throw new IllegalStateException("no answer from the credential prompt");
        }
        return requestId;
    }

    /**
     * The stored answer for a request: {ok:true,response_json} once the
     * selector returned, {ok:false,error:"pending"} while it is up, or
     * {ok:false,error:"unknown request"} for an id this process never issued
     * (a restart forgets them; the caller then asks again).
     */
    public static JSONObject result(String requestId) {
        if (requestId == null || requestId.isEmpty()) {
            return error("request_id required");
        }
        synchronized (RESULTS) {
            JSONObject stored = RESULTS.get(requestId);
            if (stored != null) { return stored; }
        }
        return error("unknown request");
    }

    /** Replace the pending entry with the Activity's answer. */
    static void deliver(String requestId, JSONObject answer) {
        if (requestId == null || requestId.isEmpty() || answer == null) { return; }
        remember(requestId, answer);
    }

    private static void remember(String requestId, JSONObject answer) {
        synchronized (RESULTS) {
            RESULTS.put(requestId, answer);
        }
    }

    private static void forget(String requestId) {
        synchronized (RESULTS) {
            RESULTS.remove(requestId);
        }
    }

    private static JSONObject error(String why) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", why == null ? "failed" : why);
        }
        catch (Throwable ignored) { }
        return result;
    }
}
