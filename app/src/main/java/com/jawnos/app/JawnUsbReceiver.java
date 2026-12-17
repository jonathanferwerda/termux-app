package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

/**
 * The answer to {@link JawnUsb#requestPermission(int)}.
 *
 * The system broadcasts the grant back to the package-scoped PendingIntent
 * made in {@code JawnUsb}; this receiver stores the answer and nothing else.
 * It is not exported, so only this app's own PendingIntent reaches it, and it
 * names the device by id - never its serial number, descriptors or payload.
 */
public class JawnUsbReceiver extends BroadcastReceiver {

    private static final String TAG = "JawnUsbReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !JawnUsb.ACTION_PERMISSION.equals(intent.getAction())) return;
        UsbDevice device = deviceFrom(intent);
        if (device == null) {
            Log.w(TAG, "a USB permission answer carried no device");
            return;
        }
        boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
        JawnUsb.notePermission(device.getDeviceId(), granted);
        Log.i(TAG, "USB permission " + (granted ? "granted" : "denied")
                + " for device " + device.getDeviceId());
    }

    private static UsbDevice deviceFrom(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
            }
            @SuppressWarnings("deprecation")
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            return device;
        } catch (Throwable t) {
            return null;
        }
    }
}
