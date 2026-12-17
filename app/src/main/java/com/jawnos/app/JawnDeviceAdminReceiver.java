package com.jawnos.app;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

import com.jawnos.shared.logger.Logger;

/**
 * The admin component behind device-owner appliance mode.
 *
 * Provisioning is the owner's act, never the app's: the device must be made
 * owner once from outside the app (see JAWNOS.md, `dpm set-device-owner`) and
 * this class never calls {@code setDeviceOwner}. It only exists so
 * {@link android.app.admin.DevicePolicyManager} has a component to bind to, and
 * so enablement shows up in the house log.
 */
public class JawnDeviceAdminReceiver extends DeviceAdminReceiver {

    private static final String LOG_TAG = "JawnDeviceAdmin";

    @Override
    public void onEnabled(Context context, Intent intent) {
        // One line, no extras: the enable intent is not our payload and nothing
        // here needs to remember it.
        Logger.logInfo(LOG_TAG, "device admin enabled");
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        Logger.logInfo(LOG_TAG, "device admin disabled");
    }
}
