package com.thegreen.vpnfwd;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: one tap to start/stop sharing from the notification shade. */
public class ShareTile extends TileService {
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override public void onStartListening() { refresh(); }

    @Override
    public void onClick() {
        Prefs.init(this);
        if (ProxyService.isRunning()) {
            startService(new Intent(this, ProxyService.class).setAction(ProxyService.ACT_STOP));
        } else {
            startForegroundService(new Intent(this, ProxyService.class));
        }
        h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 700);
        h.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 2000);
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = ProxyService.isRunning();
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("VPN Share");
        t.updateTile();
    }
}
