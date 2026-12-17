package com.jawnos.app;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: the assistant's conversation, one tap from the shade.
 *
 * It opens the same no-display assistant entry point the system's ASSIST
 * action does, so the overlay speaks without the WebUI being up. The tile's
 * ACTIVE state is the mic truth the conversation last reported, kept in a
 * pref ({@link JawnWidgets}) because this service is started fresh and has no
 * field to remember it; the overlay writes it and asks the panel to re-ask.
 * While the phone is locked the tap goes through unlockAndRun first.
 */
public final class JawnListenTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) { return; }
        tile.setLabel("Jawn listen");
        tile.setIcon(Icon.createWithResource(this, com.jawnos.R.drawable.ic_notify_chat));
        tile.setState(JawnWidgets.listening(this) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        final Intent open = JawnWidgets.assistantIntent(this);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Runnable launch = new Runnable() {
            @Override public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        PendingIntent pending = PendingIntent.getActivity(
                            JawnListenTileService.this, 0, open,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                        startActivityAndCollapse(pending);
                    } else {
                        startActivityAndCollapse(open);
                    }
                } catch (Throwable t) {
                    JawnLog.append("listen tile: could not open the assistant: " + t);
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
