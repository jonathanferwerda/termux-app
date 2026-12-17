package com.jawnos.app;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: the JawnOS panel, one tap from the shade.
 *
 * The subtitle is the same status line the dashboard widget shows, read from
 * the pref every time the panel asks (the service may have just been started,
 * so a field would be empty). The tap opens the native dashboard - the
 * control panel - not the WebUI. Tile subtitles need API 29; below that the
 * tile is the label alone.
 */
public final class JawnHouseTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) { return; }
        tile.setLabel("JawnOS");
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                tile.setSubtitle(JawnWidgets.status(this));
            } catch (Throwable t) {
                JawnLog.append("house tile: no subtitle: " + t);
            }
        }
        tile.setIcon(Icon.createWithResource(this, com.jawnos.R.mipmap.ic_launcher));
        tile.setState(Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        final Intent open = new Intent(this, JawnDashboardActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Runnable launch = new Runnable() {
            @Override public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        PendingIntent pending = PendingIntent.getActivity(
                            JawnHouseTileService.this, 0, open,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                        startActivityAndCollapse(pending);
                    } else {
                        startActivityAndCollapse(open);
                    }
                } catch (Throwable t) {
                    JawnLog.append("house tile: could not open the panel: " + t);
                }
            }
        };
        if (isLocked()) {
            unlockAndRun(launch);
        } else {
            launch.run();
        }
    }
}
