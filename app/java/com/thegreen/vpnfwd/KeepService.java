package com.thegreen.vpnfwd;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;

/**
 * Keeps hotspot sharing "on" across VPN switches. Shizzi deliberately stops its session when the VPN drops
 * (so nothing leaks). This service notices that and starts the session again the moment a VPN is back,
 * so you don't have to tap START after every VPN change.
 */
public class KeepService extends Service {
    static final String ACT_STOP = "com.thegreen.vpnfwd.KEEP_STOP";
    private static final String CH = "keep";
    private static final int NID = 9;
    static volatile boolean running = false;

    private Net net;
    private Handler h;
    private boolean gotResult, accepted = true, active;
    private String status = "", why = "";
    private long lastStart, lastNotif;
    private boolean registered;

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            gotResult = true;
            accepted = i.getBooleanExtra("accepted", true);
            active = i.getBooleanExtra("isActive", false);
            String s = i.getStringExtra("status");
            status = s == null ? "" : s;
            String e = i.getStringExtra("error"), d = i.getStringExtra("detail");
            why = (e != null && e.length() > 0) ? e : (d == null ? "" : d);
            maybeRestart();
        }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Prefs.init(this);
        promote("Keeping hotspot VPN sharing on");
        if (intent != null && ACT_STOP.equals(intent.getAction())) {
            Prefs.setBool("want_sharing", false);
            try { send("dev.shizzi.action.STOP"); } catch (Throwable ignored) {}
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running) {
            running = true;
            net = new Net(this);
            h = new Handler();
            IntentFilter f = new IntentFilter("dev.shizzi.action.SESSION_RESULT");
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_EXPORTED); else registerReceiver(rx, f);
            registered = true;
            h.post(tick);
        }
        return START_STICKY;
    }

    private void send(String action) {
        sendBroadcast(new Intent(action)
                .setComponent(new ComponentName(Installer.PKG_SHIZZI, "dev.shizzi.AutomationReceiver"))
                .putExtra("token", Prefs.str("shizzi_token")));
    }

    /** Press START again as soon as Shizzi says it is off. A deliberate VPN stop is retried almost instantly. */
    private void maybeRestart() {
        if (!Prefs.getWant() || !gotResult || !accepted || active || status.equals("LOADING")) return;
        long now = System.currentTimeMillis();
        boolean vpnStop = why.toLowerCase().contains("vpn");
        long wait = (status.equals("ERROR") && !vpnStop) ? 5000 : 600;
        if (now - lastStart < wait) return;
        lastStart = now;
        AppLog.i("Keeper: sharing stopped - starting it again");
        send("dev.shizzi.action.START");
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (!Prefs.getWant() || Prefs.str("shizzi_token").length() == 0) { stopSelf(); return; }
            try {
                send("dev.shizzi.action.QUERY_STATUS");
                maybeRestart();
                String txt = active ? "Sharing is on" : ("Restarting sharing... " + why);
                if (System.currentTimeMillis() - lastNotif > 2000) {
                    lastNotif = System.currentTimeMillis();
                    ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(NID, build(txt));
                }
            } catch (Throwable t) { AppLog.i("keeper: " + t); }
            h.postDelayed(this, 300);
        }
    };

    private Notification build(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(new NotificationChannel(CH, "Keep sharing on", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, KeepService.class).setAction(ACT_STOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int icon = getResources().getIdentifier("ic_tile", "drawable", getPackageName());
        return new Notification.Builder(this, CH).setContentTitle("VPN Forwarder").setContentText(text)
                .setSmallIcon(icon != 0 ? icon : android.R.drawable.stat_sys_data_bluetooth).setOngoing(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon != 0 ? icon : android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop).build())
                .build();
    }

    private void promote(String text) {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NID, build(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(NID, build(text));
        } catch (Throwable t) { AppLog.i("keeper foreground failed: " + t); }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (h != null) h.removeCallbacksAndMessages(null);
        if (registered) try { unregisterReceiver(rx); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
