package com.jawnos.app;

import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.net.MacAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * The CompanionDeviceManager chooser behind the {@code ble.associate} verb.
 *
 * A watch, a band or a headset paired this way is "associated" in Android's own
 * book: the system remembers it, skips the generic Bluetooth settings dance,
 * and (through {@link JawnCompanionService}) can tell the app when it appears or
 * disappears. The request carries an empty device filter, so the chooser offers
 * every nearby Bluetooth device the person may pick; nothing is filtered out on
 * their behalf.
 *
 * The activity is translucent and not exported: it is only the pairing flow,
 * started by the app's own device bridge. The association is stored in the
 * presence preferences (address and profile name only - never a secret) so the
 * bridge can answer even on an Android version whose manager call fails.
 */
public class JawnCompanionActivity extends Activity {

    private static final int REQUEST_CHOOSER = 4205;
    static final String KEY_ASSOCIATIONS = "associations";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        CompanionDeviceManager manager = manager(this);
        if (manager == null) {
            toast("This phone cannot pair companion devices.");
            finish();
            return;
        }
        AssociationRequest request = new AssociationRequest.Builder()
                .addDeviceFilter(new BluetoothDeviceFilter.Builder().build())
                .build();
        CompanionDeviceManager.Callback callback = new CompanionDeviceManager.Callback() {
            /** Android 12 and earlier: the system hands back a chooser to run. */
            @Override
            public void onDeviceFound(IntentSender chooserLauncher) {
                if (chooserLauncher == null) {
                    finish();
                    return;
                }
                try {
                    startIntentSenderForResult(chooserLauncher, REQUEST_CHOOSER,
                            null, 0, 0, 0);
                } catch (Throwable t) {
                    JawnLog.append("companion: the pairing chooser could not open: " + t);
                    toast("The pairing chooser could not open.");
                    finish();
                }
            }

            /** Android 13+: the system ran its own flow and made the link. */
            @Override
            public void onAssociationCreated(AssociationInfo info) {
                String address = macString(info);
                remember(JawnCompanionActivity.this, address, profileName(info));
                toast("Device paired.");
                JawnPhoneBridge.notifyHouse(JawnCompanionActivity.this, "ble_presence");
                finish();
            }

            @Override
            public void onFailure(CharSequence error) {
                String sentence = error == null ? "" : String.valueOf(error).trim();
                JawnLog.append("companion: pairing failed: "
                        + (sentence.isEmpty() ? "(no reason given)" : sentence));
                toast(sentence.isEmpty() ? "The device was not paired." : sentence);
                finish();
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                manager.associate(request, ContextCompat.getMainExecutor(this), callback);
            } else {
                manager.associate(request, callback, new Handler(Looper.getMainLooper()));
            }
        } catch (Throwable t) {
            JawnLog.append("companion: associate failed: " + t);
            toast("This phone could not start pairing.");
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_CHOOSER) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (resultCode == RESULT_OK && data != null) {
            String address = "";
            String type = "device";
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    AssociationInfo info =
                            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION,
                                    AssociationInfo.class);
                    address = macString(info);
                    type = profileName(info);
                } catch (Throwable ignored) { }
            }
            if (address.isEmpty()) {
                try {
                    BluetoothDevice device =
                            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE);
                    if (device != null) address = device.getAddress();
                } catch (Throwable ignored) { }
            }
            if (!address.isEmpty()) {
                remember(this, address, type);
                toast("Device paired.");
                JawnPhoneBridge.notifyHouse(this, "ble_presence");
            }
        }
        finish();
    }

    // ---- associations ----------------------------------------------------

    /** The app's associations, newest API first with the stored list as fallback. */
    public static JSONArray associations(Context context) {
        JSONArray out = new JSONArray();
        CompanionDeviceManager manager = manager(context);
        try {
            if (manager != null && Build.VERSION.SDK_INT >= 33) {
                List<AssociationInfo> mine = manager.getMyAssociations();
                if (mine != null) {
                    for (AssociationInfo info : mine) {
                        JSONObject row = new JSONObject();
                        row.put("address", macString(info));
                        row.put("type", profileName(info));
                        out.put(row);
                    }
                }
            } else if (manager != null) {
                List<String> mine = manager.getAssociations();
                if (mine != null) {
                    for (String address : mine) {
                        JSONObject row = new JSONObject();
                        row.put("address", address);
                        row.put("type", "device");
                        out.put(row);
                    }
                }
            }
        } catch (Throwable t) {
            JawnLog.append("companion: association list failed: " + t);
        }
        if (out.length() == 0) {
            try {
                JSONArray stored = stored(context);
                for (int i = 0; i < stored.length(); i++) {
                    JSONObject row = stored.optJSONObject(i);
                    if (row == null) continue;
                    JSONObject outRow = new JSONObject();
                    outRow.put("address", row.optString("address", ""));
                    outRow.put("type", row.optString("type", "device"));
                    out.put(outRow);
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** Store one association (address and type only), newest first. */
    static void remember(Context context, String address, String type) {
        if (address == null || address.isEmpty()) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(
                    JawnBlePresence.PREFS, Context.MODE_PRIVATE);
            JSONArray old = stored(context);
            JSONArray out = new JSONArray();
            JSONObject row = new JSONObject();
            row.put("address", address);
            row.put("type", type == null || type.isEmpty() ? "device" : type);
            row.put("at", System.currentTimeMillis());
            out.put(row);
            for (int i = 0; i < old.length(); i++) {
                JSONObject previous = old.optJSONObject(i);
                if (previous == null) continue;
                if (address.equalsIgnoreCase(previous.optString("address", ""))) continue;
                out.put(previous);
            }
            prefs.edit().putString(KEY_ASSOCIATIONS, out.toString()).apply();
            JawnLog.append("companion: an association was stored ("
                    + row.optString("type", "device") + ")");
        } catch (Throwable t) {
            JawnLog.append("companion: could not store the association: " + t);
        }
    }

    static JSONArray stored(Context context) {
        try {
            String json = context.getSharedPreferences(JawnBlePresence.PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_ASSOCIATIONS, "");
            if (json != null && !json.isEmpty()) return new JSONArray(json);
        } catch (Throwable ignored) { }
        return new JSONArray();
    }

    // ---- helpers ---------------------------------------------------------

    private static CompanionDeviceManager manager(Context context) {
        try {
            return (CompanionDeviceManager)
                    context.getSystemService(Context.COMPANION_DEVICE_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    static String macString(AssociationInfo info) {
        if (info == null) return "";
        if (Build.VERSION.SDK_INT < 33) return "";
        try {
            MacAddress mac = info.getDeviceMacAddress();
            return mac == null ? "" : mac.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** "android.companion.watch" -> "watch"; "device" when the OS did not say. */
    static String profileName(AssociationInfo info) {
        if (info == null || Build.VERSION.SDK_INT < 33) return "device";
        try {
            String profile = info.getDeviceProfile();
            if (profile == null || profile.isEmpty()) return "device";
            int dot = profile.lastIndexOf('.');
            return dot >= 0 && dot + 1 < profile.length()
                    ? profile.substring(dot + 1) : profile;
        } catch (Throwable t) {
            return "device";
        }
    }

    private void toast(String sentence) {
        try {
            Toast.makeText(this, sentence, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) { }
    }
}
