package com.jawnos.app;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: the system-wide door to circle-to-search. The
 * dashboard button only circles over JawnOS itself; this tile, added by
 * the user to the QS panel, opens the circle surface over whatever app
 * is underneath — which is the capture the look flow needs. Tapping it
 * while locked asks for unlock first (isLocked -> unlockAndRun).
 */
public final class JawnCircleTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) { return; }
        tile.setLabel("Jawn circle");
        tile.setIcon(Icon.createWithResource(this, com.jawnos.R.drawable.ic_service_notification));
        tile.setState(Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        final Intent open = new Intent(this, JawnCircleActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Runnable launch = new Runnable() {
            @Override public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        PendingIntent pending = PendingIntent.getActivity(
                            JawnCircleTileService.this, 0, open,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                        startActivityAndCollapse(pending);
                    } else {
                        startActivityAndCollapse(open);
                    }
                } catch (Throwable t) {
                    JawnLog.append("circle tile: could not open circle surface: " + t);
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
