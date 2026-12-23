package com.jawnos.app;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.ArrayList;

/**
 * Interactive grant-all screen for the device permissions jawn's utilities use.
 * Launched from the JawnOS dashboard ("Grant device permissions"). Covers the
 * runtime permissions behind the termux-* commands plus the special-access
 * pages (overlay, notification listener, background location).
 */
public class JawnPermissionsActivity extends Activity {

    private static final int REQUEST_CODE = 4201;
    private static final int REQUEST_BACKGROUND_LOCATION = 4202;

    private TextView status;

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Android 15+ draws the window edge-to-edge even when the app has not
        // opted in; the scrolling column below is padded by the bars and the
        // cutout so the title and the last button are never hidden under them.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(30, 30, 30, 30);

        TextView title = new TextView(this);
        title.setTextSize(22);
        title.setText("JawnOS device permissions");
        ll.addView(title);

        status = new TextView(this);
        ll.addView(status);

        add(ll, "Request all runtime permissions", new Runnable() {
            public void run() { requestAll(); }
        });
        add(ll, "Alarms: show over the screen (overlay)", new Runnable() {
            public void run() {
                open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
            }
        });
        if (Build.VERSION.SDK_INT >= 31) {
            // Exact alarms are their own access on Android 12+. USE_EXACT_ALARM
            // normally grants it, but a device can have it turned off; an alarm
            // should then still ring (late) instead of vanishing.
            add(ll, "Alarms: exact timing", new Runnable() {
                public void run() {
                    open(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + getPackageName()));
                }
            });
        }
        if (Build.VERSION.SDK_INT >= 34) {
            // USE_FULL_SCREEN_INTENT became a special access in Android 14.
            // Android revokes it on every APK update for a sideloaded build, so
            // the alarm does not depend on it any more: the overlay above opens
            // the same face, locked or unlocked. This page is for a person who
            // still wants the platform's own full-screen intent.
            add(ll, "Alarms: full-screen intent (optional)", new Runnable() {
                public void run() {
                    open(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + getPackageName()));
                }
            });
        }
        add(ll, "Notification access (the notification list)", new Runnable() {
            public void run() {
                open(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, null);
            }
        });
        add(ll, "Accessibility service (read screens)", new Runnable() {
            public void run() {
                open(Settings.ACTION_ACCESSIBILITY_SETTINGS, null);
            }
        });
        add(ll, "Location: allow all the time", new Runnable() {
            public void run() { requestBackgroundLocation(); }
        });
        add(ll, "Location services: turn on", new Runnable() {
            public void run() {
                open(Settings.ACTION_LOCATION_SOURCE_SETTINGS, null);
            }
        });

        ScrollView sv = new ScrollView(this);
        sv.addView(ll);
        setContentView(sv);
        ViewCompat.setOnApplyWindowInsetsListener(sv, (v, insets) -> {
            Insets bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
    }

    protected void onResume() {
        super.onResume();
        updateStatus();
        // A grant made while the bridge is already running arms the message
        // store observer and catches up what arrived earlier.
        DeviceService.armSmsBridge(this);
    }

    private String[] runtimePermissions() {
        ArrayList<String> l = new ArrayList<>();
        l.add(android.Manifest.permission.CAMERA);
        l.add(android.Manifest.permission.RECORD_AUDIO);
        l.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
        l.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
        l.add(android.Manifest.permission.READ_SMS);
        l.add(android.Manifest.permission.RECEIVE_SMS);
        l.add(android.Manifest.permission.SEND_SMS);
        l.add(android.Manifest.permission.READ_CALL_LOG);
        l.add(android.Manifest.permission.READ_CONTACTS);
        l.add(android.Manifest.permission.WRITE_CONTACTS);
        // the phone app's own half: termux-telephony-call needs CALL_PHONE and the
        // call-state listener needs READ_PHONE_STATE, both declared in the manifest
        l.add(android.Manifest.permission.READ_PHONE_STATE);
        l.add(android.Manifest.permission.CALL_PHONE);
        l.add(android.Manifest.permission.USE_BIOMETRIC);
        // jawn posts its own notifications (JawnNotifyReceiver), so from Android 13
        // the badge on the app icon needs this; without it NotificationService drops
        // every post as "by user request".
        // Android 10 gates the step counter/detector sensors behind the
        // activity-recognition runtime grant; the sensor bridge reports the
        // step sensors only when this is held.
        if (Build.VERSION.SDK_INT >= 29) {
            l.add(android.Manifest.permission.ACTIVITY_RECOGNITION);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            l.add("android.permission.POST_NOTIFICATIONS");
            // Android 13 also gates Wi-Fi scan results and the current SSID
            // behind this permission; the Network app reads both.
            l.add("android.permission.NEARBY_WIFI_DEVICES");
        }
        if (Build.VERSION.SDK_INT >= 31) {
            l.add("android.permission.BLUETOOTH_SCAN");
            l.add("android.permission.BLUETOOTH_CONNECT");
        }
        // The house keeps its files on /sdcard and reads them through the file
        // system under "all files access" (requested below), not MediaStore, so
        // Android 13's split media permissions add nothing - and, never declared
        // in the manifest, they could only report "missing" forever.
        if (Build.VERSION.SDK_INT < 33) {
            l.add(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        return l.toArray(new String[0]);
    }

    private void requestAll() {
        ArrayList<String> missing = new ArrayList<>();
        for (String p : runtimePermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQUEST_CODE);
            return;
        }
        // /sdcard is read through the file system, not MediaStore, so a media
        // permission is not enough: the house needs "all files access".
        if (Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
            open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                android.net.Uri.parse("package:" + getPackageName()));
            return;
        }
        // The foreground permissions are in place. The one the termux-* commands
        // that run from a background broadcast receiver still need - and that the
        // normal dialog never covers - is "all the time" location.
        if (needsBackgroundLocation()) {
            requestBackgroundLocation();
        } else {
            Toast.makeText(this, "All runtime permissions already granted", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean needsBackgroundLocation() {
        return Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED;
    }

    /**
     * ACCESS_BACKGROUND_LOCATION is not a normal dialog grant. On Android 11+
     * requesting it only offers "Allow in settings", which opens this app's
     * location page where the user picks "Allow all the time"; without it a
     * background service (termux-location in jawn's utilities) answers
     * "Failed to get location". Foreground location must be granted first.
     */
    private void requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Background location is not required before Android 10", Toast.LENGTH_SHORT).show();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Grant foreground location first", Toast.LENGTH_SHORT).show();
            requestAll();
            return;
        }
        requestPermissions(new String[]{ android.Manifest.permission.ACCESS_BACKGROUND_LOCATION }, REQUEST_BACKGROUND_LOCATION);
    }

    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        updateStatus();
        DeviceService.armSmsBridge(this);
        if (code == REQUEST_CODE && needsBackgroundLocation()) {
            // foreground just came through; step straight to the background page
            requestBackgroundLocation();
        } else if (code == REQUEST_BACKGROUND_LOCATION && needsBackgroundLocation()) {
            Toast.makeText(this, "Still not granted - choose \"Allow all the time\" (and Precise) on the page that opens", Toast.LENGTH_LONG).show();
        }
    }

    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        for (String p : runtimePermissions()) {
            boolean ok = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
            sb.append(p.replace("android.permission.", "")).append(": ").append(ok ? "granted" : "missing").append('\n');
        }
        sb.append("location services: ").append(locationServicesOn() ? "on" : "OFF").append('\n');
        sb.append("overlay: ").append(Settings.canDrawOverlays(this) ? "granted" : "missing").append('\n');
        if (Build.VERSION.SDK_INT >= 29) {
            boolean bg = checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
            sb.append("background location: ").append(bg ? "granted" : "missing").append('\n');
        }
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            boolean exact = true;
            try { exact = am == null || am.canScheduleExactAlarms(); } catch (Exception e) { exact = true; }
            sb.append("exact alarms: ").append(exact ? "granted" : "missing (alarms ring late)").append('\n');
        }
        if (Build.VERSION.SDK_INT >= 34) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            boolean fsi = nm != null && nm.canUseFullScreenIntent();
            // The overlay grant opens the alarm face on every screen state and
            // survives an update; the full-screen intent is a bonus the system
            // resets on each update, so it is not a "missing" failure here.
            sb.append("alarms over the lock screen: ")
              .append(fsi ? "granted" : (Settings.canDrawOverlays(this) ? "optional (overlay is set)" : "missing"))
              .append('\n');
        }
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        sb.append("notification access: ").append(flat != null && flat.contains(getPackageName()) ? "granted" : "missing").append('\n');
        sb.append("accessibility service: ")
          .append(JawnAccessibilityService.isEnabled(this) ? "granted" : "missing");
        status.setText(sb.toString());
    }

    private boolean locationServicesOn() {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void open(String action, Uri data) {
        try {
            Intent i = new Intent(action);
            if (data != null) i.setData(data);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open settings page", Toast.LENGTH_SHORT).show();
        }
    }

    private void add(LinearLayout ll, String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { action.run(); }
        });
        ll.addView(b);
    }
}
