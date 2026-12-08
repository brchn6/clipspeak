package com.clipspeak;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * The "ClipSpeak" tile in the Quick Settings panel (swipe down from the top).
 * One tap shows or hides the paperclip. If the reader is switched off, the
 * tap opens the app, where it can be turned back on.
 */
public class ClipTile extends TileService {

    /** Ask Android to redraw the tile after the state changed elsewhere. */
    static void refresh(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, ClipTile.class));
        } catch (Exception ignored) {
            // The tile is not added to the panel: nothing to refresh.
        }
    }

    @Override
    public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        ReadService s = ReadService.instance;
        if (s == null) {
            t.setState(Tile.STATE_INACTIVE);
            if (Build.VERSION.SDK_INT >= 29) t.setSubtitle("Off");
        } else {
            boolean hidden = s.isHidden();
            t.setState(hidden ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= 29) t.setSubtitle(hidden ? "Hidden" : "Showing");
        }
        t.updateTile();
    }

    @Override
    public void onClick() {
        ReadService s = ReadService.instance;
        if (s == null) {
            openApp();
            return;
        }
        if (s.isHidden()) s.showBubbleAgain();
        else s.hideBubble();
        onStartListening();
    }

    private void openApp() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE));
        } else {
            startActivityAndCollapse(i);
        }
    }
}
