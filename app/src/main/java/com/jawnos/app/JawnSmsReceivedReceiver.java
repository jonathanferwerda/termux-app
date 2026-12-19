package com.jawnos.app;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Telephony;
import android.util.Log;

/**
 * The non-default inbox. With RECEIVE_SMS, Android delivers SMS_RECEIVED to
 * every app that is not the default messaging app (the default app gets
 * SMS_DELIVER instead). The default app writes the message into the shared
 * telephony store; this receiver waits briefly for that row to land, then asks
 * the house to read the store. The ContentObserver in DeviceService catches
 * the same insert while the process is alive; the delay covers the provider
 * write landing after this broadcast.
 */
public class JawnSmsReceivedReceiver extends BroadcastReceiver {
    private static final String TAG = "JawnSmsReceived";
    private static final long DELAY_MS = 1500;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        if (JawnSms.isDefaultSmsApp(context)) return;
        if (context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED) return;
        final PendingResult result = goAsync();
        final Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(DELAY_MS);
                JawnPhoneBridge.notifyHouse(app, "sms");
            } catch (Throwable t) {
                Log.e(TAG, "sms received check: " + t);
            } finally {
                result.finish();
            }
        }, "jawn-sms-received");
        worker.start();
    }
}
