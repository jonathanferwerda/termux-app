package com.jawnos.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * The assistant settings entry (voice_interaction_service.xml's
 * settingsActivity): the system's "assistant settings" gear opens this,
 * and it lands on the dashboard — the app's own settings surface, where
 * the Assistant card shows the role state. Translucent and finish-at-once
 * like the assist activity; exported because the system settings app
 * launches it.
 */
public class JawnAssistantSettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Intent open = new Intent(this, JawnDashboardActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(open);
        } catch (Throwable t) {
            JawnLog.append("assistant settings: could not open dashboard: " + t);
        } finally {
            finish();
        }
    }
}
