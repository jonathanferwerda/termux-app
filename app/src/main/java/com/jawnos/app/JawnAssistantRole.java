package com.jawnos.app;

import android.app.Activity;
import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;

/**
 * Is JawnOS the default assistant, and how to ask for that role?
 *
 * Status vocabulary:
 *   "yes"         - JawnOS currently holds the Assistant role.
 *   "no"          - the role exists on this device but another (or no)
 *                   assistant holds it.
 *   "unavailable" - pre-API-29, or the device reports the role unavailable.
 *   "unknown"     - could not be determined (null context/service, error).
 *
 * RoleManager is API 29+, so every reference to it lives in the separate
 * nested Api29 class below, mirroring JawnHomeActivity.Role: this outer
 * class only touches it behind an SDK_INT check, and no API 26-28 code path
 * resolves RoleManager at all.
 */
public final class JawnAssistantRole {

    private JawnAssistantRole() { }

    public static String status(Context context) {
        if (context == null) { return "unknown"; }
        if (Build.VERSION.SDK_INT < 29) { return "unavailable"; }
        try {
            return Api29.status(context);
        } catch (Throwable t) {
            JawnLog.append("assistant role: status check failed: " + t);
            return "unknown";
        }
    }

    public static boolean isAvailable(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 29) { return false; }
        try {
            return Api29.isAvailable(context);
        } catch (Throwable t) {
            JawnLog.append("assistant role: availability check failed: " + t);
            return false;
        }
    }

    /**
     * Ask for the Assistant role. On API 29+ with the role available this
     * fires the system role-request dialog, whose result comes back to the
     * activity under {@code requestCode}; in every other case it falls back
     * to the system voice-input settings screen, which is also the only
     * door on older Android versions.
     */
    public static void request(Activity activity, int requestCode) {
        if (activity == null) { return; }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                if (Api29.request(activity, requestCode)) { return; }
            } catch (Throwable t) {
                JawnLog.append("assistant role: request failed: " + t);
            }
        }
        openSettings(activity);
    }

    /** The settings screen where the default assistant is chosen. */
    public static void openSettings(Activity activity) {
        if (activity == null) { return; }
        try {
            activity.startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
            return;
        } catch (Throwable t) {
            JawnLog.append("assistant role: voice input settings unavailable: " + t);
        }
        try {
            activity.startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Throwable t2) {
            JawnLog.append("assistant role: settings unavailable: " + t2);
        }
    }

    /**
     * API 29+ RoleManager access, kept in its own class so the outer class
     * never resolves RoleManager on API 26-28 (same pattern as
     * JawnHomeActivity.Role).
     */
    private static final class Api29 {

        static String status(Context context) {
            RoleManager rm = roleManager(context);
            if (rm == null) { return "unknown"; }
            if (!rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                return "unavailable";
            }
            return rm.isRoleHeld(RoleManager.ROLE_ASSISTANT) ? "yes" : "no";
        }

        static boolean isAvailable(Context context) {
            RoleManager rm = roleManager(context);
            return rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT);
        }

        /** Returns false when the role cannot be asked for here. */
        static boolean request(Activity activity, int requestCode) {
            RoleManager rm = roleManager(activity);
            if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                return false;
            }
            Intent intent = rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT);
            if (intent == null) { return false; }
            activity.startActivityForResult(intent, requestCode);
            return true;
        }

        private static RoleManager roleManager(Context context) {
            Object service = context.getSystemService(Context.ROLE_SERVICE);
            return service instanceof RoleManager ? (RoleManager) service : null;
        }
    }
}
