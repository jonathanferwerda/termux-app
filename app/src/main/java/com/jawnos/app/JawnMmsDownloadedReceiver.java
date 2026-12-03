package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The system MMS pull finished. The message is in the store; ask the house to
 * file it now instead of waiting for the five-minute timer.
 */
public class JawnMmsDownloadedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        JawnPhoneBridge.notifyHouse(context, "mms");
    }
}
