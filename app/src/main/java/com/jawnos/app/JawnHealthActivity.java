package com.jawnos.app;

import android.os.Build;
import android.os.Bundle;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.health.connect.client.PermissionController;

import java.util.HashSet;
import java.util.Set;

/**
 * The screen behind {@code health.request_permissions}.
 *
 * Health Connect grants are not Android runtime permissions, so they cannot
 * go through {@link JawnPermissionsActivity}; the platform's own permission
 * contract is the only way to ask. The activity is translucent and finishes
 * as soon as the person answers, storing the granted read set in
 * {@link JawnHealth#PREFS}. A device without Health Connect (or with the app
 * too old) finishes immediately instead of showing an empty screen.
 */
public class JawnHealthActivity extends ComponentActivity {

    private ActivityResultLauncher<Set<String>> permissions;
    private boolean launched;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 26 || !JawnHealth.isAvailable(this)) {
            finish();
            return;
        }
        permissions = registerForActivityResult(
            PermissionController.createRequestPermissionResultContract(),
            granted -> {
                JawnHealth.recordGrant(this, granted);
                finish();
            });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (permissions == null || launched) return;
        launched = true;
        try {
            permissions.launch(new HashSet<>(JawnHealth.permissions()));
        } catch (Throwable t) {
            // A provider that answered SDK_AVAILABLE but has no permission
            // screen must still degrade quietly rather than crash the app.
            finish();
        }
    }
}
