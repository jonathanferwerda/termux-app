package com.jawnos.app;

import android.companion.CompanionDeviceService;

/**
 * Presence callbacks for a device associated through
 * {@link JawnCompanionActivity} (Android 12+).
 *
 * The framework binds this service and calls it when an associated watch, band
 * or headset appears or disappears. It says nothing about the device: no MAC
 * reaches the log or the house, only the same {@code ble_presence} cue the
 * scanner sends when it hears a filtered advertiser. The scanner and this
 * service are independent sources of the same signal.
 */
public class JawnCompanionService extends CompanionDeviceService {

    @Override
    @SuppressWarnings("deprecation")
    public void onDeviceAppeared(String address) {
        JawnLog.append("companion: an associated device appeared");
        JawnPhoneBridge.notifyHouse(this, "ble_presence");
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onDeviceDisappeared(String address) {
        JawnLog.append("companion: an associated device disappeared");
        JawnPhoneBridge.notifyHouse(this, "ble_presence");
    }
}
