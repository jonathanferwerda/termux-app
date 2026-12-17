package com.jawnos.app;

import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import com.jawnos.shared.logger.Logger;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Device owner appliance mode: the policy half of the DeviceService
 * {@code device.owner_*} verbs.
 *
 * The device is provisioned as owner once, from outside the app (JAWNOS.md,
 * `adb shell dpm set-device-owner com.jawnos/.app.JawnDeviceAdminReceiver`).
 * Nothing here calls {@code setDeviceOwner}; every mutating verb first checks
 * {@link DevicePolicyManager#isDeviceOwnerApp} and answers
 * {@code {ok:false,error:"not_device_owner"}} when this app is not the owner,
 * before it touches any policy.
 *
 * Each verb writes its answer into the DeviceService reply object, so the
 * bridge keeps one shape: {@code {id, ok, result}} or {@code {id, ok, error}}.
 * PEMs, permission payloads and other secrets are never logged or echoed.
 */
public final class JawnDeviceOwner {

    private static final String LOG_TAG = "JawnDeviceOwner";

    public static final String ERROR_NOT_DEVICE_OWNER = "not_device_owner";

    private JawnDeviceOwner() { }

    private static DevicePolicyManager manager(Context context) {
        return (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    private static ComponentName admin(Context context) {
        return new ComponentName(context, JawnDeviceAdminReceiver.class);
    }

    /**
     * The gate every mutating verb runs first. Returns false (with the answer
     * already written) unless this package is the active device owner.
     */
    private static boolean requireOwner(Context context, JSONObject reply) throws Exception {
        DevicePolicyManager dpm = manager(context);
        if (dpm != null && dpm.isDeviceOwnerApp(context.getPackageName())) return true;
        reply.put("ok", false);
        reply.put("error", ERROR_NOT_DEVICE_OWNER);
        return false;
    }

    /** Read-only: safe to call on a device that was never provisioned. */
    public static void status(Context context, JSONObject reply) throws Exception {
        DevicePolicyManager dpm = manager(context);
        String pkg = context.getPackageName();
        boolean owner = dpm != null && dpm.isDeviceOwnerApp(pkg);
        JSONObject result = new JSONObject();
        result.put("admin_active", dpm != null && dpm.isAdminActive(admin(context)));
        result.put("device_owner", owner);
        result.put("lock_task_permitted", owner && dpm.isLockTaskPermitted(pkg));
        result.put("package", pkg);
        reply.put("ok", true);
        reply.put("result", result);
    }

    /**
     * Allow this package as the lock-task target and raise or release the
     * kiosk face. The allowlist stays in place while the app is the owner;
     * {@code lock_task_permitted} reports that policy, and {@code enter}
     * chooses whether the task is actually held.
     */
    public static void lockTask(Context context, boolean enter, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        DevicePolicyManager dpm = manager(context);
        String pkg = context.getPackageName();
        dpm.setLockTaskPackages(admin(context), new String[] { pkg });
        boolean permitted = dpm.isLockTaskPermitted(pkg);

        JSONObject result = new JSONObject();
        result.put("lock_task_permitted", permitted);
        result.put("enter", enter);
        boolean launched = false;
        if (permitted) {
            Intent intent = new Intent(context, JawnKioskActivity.class);
            intent.putExtra(JawnKioskActivity.EXTRA_ENTER, enter);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            try {
                context.startActivity(intent);
                launched = true;
            } catch (Throwable t) {
                Logger.logInfo(LOG_TAG, "kiosk face could not start: " + t.getClass().getSimpleName());
            }
        }
        result.put("launched", launched);
        result.put("lock_task_active", lockTaskActive(context));
        reply.put("ok", true);
        reply.put("result", result);
    }

    /** Grant one runtime permission silently. Only while this app is the owner. */
    public static void grant(Context context, String permission, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        if (permission == null || permission.trim().isEmpty()) {
            reply.put("ok", false);
            reply.put("error", "permission_required");
            return;
        }
        boolean granted = manager(context).setPermissionGrantState(
                admin(context), context.getPackageName(), permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
        JSONObject result = new JSONObject();
        result.put("granted", granted);
        reply.put("ok", true);
        reply.put("result", result);
    }

    /** Put one runtime permission back to the user's own choice. Owner only. */
    public static void revoke(Context context, String permission, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        if (permission == null || permission.trim().isEmpty()) {
            reply.put("ok", false);
            reply.put("error", "permission_required");
            return;
        }
        boolean revoked = manager(context).setPermissionGrantState(
                admin(context), context.getPackageName(), permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT);
        JSONObject result = new JSONObject();
        result.put("revoked", revoked);
        reply.put("ok", true);
        reply.put("result", result);
    }

    /**
     * Install a CA certificate from a PEM string. The PEM is passed straight
     * to the platform and is never logged, echoed or put in the error message.
     */
    public static void installCa(Context context, String pem, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        if (pem == null || !pem.contains("BEGIN CERTIFICATE")) {
            reply.put("ok", false);
            reply.put("error", "invalid_pem");
            return;
        }
        boolean installed = false;
        try {
            installed = manager(context).installCaCert(
                    admin(context), pem.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            // The platform message can quote the input; keep it out of both the
            // answer and the log.
            Logger.logInfo(LOG_TAG, "CA install refused: " + t.getClass().getSimpleName());
        }
        JSONObject result = new JSONObject();
        result.put("installed", installed);
        reply.put("ok", true);
        reply.put("result", result);
    }

    /** Reboot the appliance. Owner only; the platform refuses everyone else. */
    public static void reboot(Context context, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        manager(context).reboot(admin(context));
        JSONObject result = new JSONObject();
        result.put("rebooting", true);
        reply.put("ok", true);
        reply.put("result", result);
    }

    /**
     * Release the house. Destructive to the appliance, so an explicit
     * {@code confirm:true} is required in addition to the owner gate.
     */
    public static void remove(Context context, boolean confirm, JSONObject reply) throws Exception {
        if (!requireOwner(context, reply)) return;
        if (!confirm) {
            reply.put("ok", false);
            reply.put("error", "confirm_required");
            return;
        }
        manager(context).clearDeviceOwnerApp(context.getPackageName());
        Logger.logInfo(LOG_TAG, "device owner cleared");
        JSONObject result = new JSONObject();
        result.put("removed", true);
        reply.put("ok", true);
        reply.put("result", result);
    }

    private static boolean lockTaskActive(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        } catch (Throwable t) {
            return false;
        }
    }
}
