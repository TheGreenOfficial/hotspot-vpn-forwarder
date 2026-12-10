package com.thegreen.vpnfwd;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Foreground service that owns the proxy, the network watcher and (optionally)
 * the root router. Everything survives screen-off thanks to a partial wake lock
 * and a Wi-Fi lock.
 */
public class ProxyService extends Service {

    static final String ACT_STOP = "com.thegreen.vpnfwd.STOP";
    static final String ACT_RESTART = "com.thegreen.vpnfwd.RESTART";
    private static final String CHANNEL = "vpnfwd";
    private static final int NOTIF_ID = 7;

    static volatile ProxyService inst;
    static volatile String rootStatus = "off";

    Net net;
    ProxyServer server;
    private RootRouter router;
    private HandlerThread worker;
    private Handler wh;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private boolean prevHadVpn;
    private boolean rootChecked, rootOk, lastRootPref;
    private long rootRetryAt;
    private volatile boolean alive;

    static boolean isRunning() { return inst != null && inst.alive; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Prefs.init(this);
        String act = intent != null ? intent.getAction() : null;
        if (ACT_STOP.equals(act)) {
            // must still satisfy the foreground contract if we were started as FGS
            promote();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (alive) {
            if (ACT_RESTART.equals(act)) { shutdown(); begin(); }
            return START_STICKY;
        }
        begin();
        return START_STICKY;
    }

    // ------------------------------------------------------------------ start / stop

    private void promote() {
        try {
            Notification n = buildNotification("Starting...");
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(NOTIF_ID, n);
        } catch (Throwable t) {
            AppLog.i("startForeground failed: " + t);
        }
    }

    private void begin() {
        inst = this;
        promote();
        alive = true;
        AppLog.i("Service starting (port " + Prefs.port() + ", policy " + Prefs.policy() + ")");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VpnFwd:proxy");
        wake.setReferenceCounted(false);
        wake.acquire();
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VpnFwd:wifi");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        } catch (Throwable t) { wifi = null; }

        worker = new HandlerThread("vpnfwd-worker");
        worker.start();
        wh = new Handler(worker.getLooper());
        router = new RootRouter();
        rootChecked = false; rootOk = false; rootRetryAt = 0; lastRootPref = false;
        rootStatus = Prefs.root() ? "starting..." : "off";

        net = new Net(this);
        server = new ProxyServer(net);
        server.start(Prefs.port());
        prevHadVpn = false;
        net.start(new Net.Listener() {
            @Override public void onNetworkEvent(final Network lostVpn) {
                wh.post(new Runnable() { @Override public void run() { onNet(lostVpn); } });
            }
        });
        wh.post(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!alive) return;
            try {
                net.refresh();
                server.syncListeners(net.hotspotIfaces());
                rootTick();
                updateNotification();
            } catch (Throwable t) {
                AppLog.i("tick error: " + t);
            }
            if (alive) wh.postDelayed(this, 2500);
        }
    };

    /** Runs on the worker thread whenever any network changed. */
    private void onNet(Network lostVpn) {
        if (!alive) return;
        boolean hasVpn = net.vpn != null;
        if (lostVpn != null) {
            AppLog.i("VPN network lost/changed");
            server.closeVpnSessions(lostVpn);
        }
        if (hasVpn && !prevHadVpn) {
            AppLog.i("VPN detected on " + net.vpnIface + " - new connections will use it");
            if (Prefs.policy() != Prefs.POLICY_DIRECT) server.closeDirectSessions();
        }
        if (!hasVpn && prevHadVpn) AppLog.i("VPN is gone");
        try { server.syncListeners(net.hotspotIfaces()); } catch (Throwable t) { AppLog.i("listener sync: " + t); }
        prevHadVpn = hasVpn;
        if (Prefs.policy() == Prefs.POLICY_VPN_ONLY && !hasVpn) server.closeAll();
        try { rootTick(); } catch (Throwable t) { AppLog.i("root error: " + t); }
        updateNotification();
    }

    private void rootTick() {
        boolean want = Prefs.root();
        if (!want) {
            if (router.applied) { AppLog.i("Root routing removed"); router.clear(); }
            rootStatus = "off";
            lastRootPref = false;
            rootChecked = false;
            return;
        }
        if (!lastRootPref) { lastRootPref = true; rootChecked = false; }
        if (!rootChecked) {
            rootChecked = true;
            rootOk = RootRouter.hasRoot();
            AppLog.i(rootOk ? "Root access granted" : "Root NOT available (no su / permission denied)");
        }
        if (!rootOk) { rootStatus = "no root access"; return; }
        if (net.vpn == null) {
            if (router.applied) { router.clear(); AppLog.i("Root routing removed (VPN is gone)"); }
            rootStatus = "waiting for a VPN";
            return;
        }
        List<Net.IfaceAddr> downs = new ArrayList<Net.IfaceAddr>();
        for (Net.IfaceAddr a : net.addrs()) if (a.likelyHotspot) downs.add(a);
        if (downs.isEmpty()) { rootStatus = "waiting for the hotspot"; if (router.applied) router.clear(); return; }
        List<InetAddress> dns = net.vpnDns;
        String k = RootRouter.key(net.vpnIface, downs, dns);
        if (router.applied && k.equals(router.appliedKey)) { rootStatus = "ACTIVE: hotspot -> " + net.vpnIface; return; }
        if (System.currentTimeMillis() < rootRetryAt) return;
        String r = router.apply(net.vpnIface, downs, dns);
        AppLog.i("Root routing: " + r);
        if (router.applied) rootStatus = "ACTIVE: hotspot -> " + net.vpnIface;
        else { rootStatus = "failed: " + r; rootRetryAt = System.currentTimeMillis() + 15000; }
    }

    private void shutdown() {
        alive = false;
        try { if (net != null) net.stop(); } catch (Throwable ignored) {}
        try { if (server != null) server.stop(); } catch (Throwable ignored) {}
        if (router != null) {
            final RootRouter rr = router;
            Thread t = new Thread(new Runnable() { @Override public void run() { rr.clear(); } });
            t.start();
            try { t.join(4000); } catch (InterruptedException ignored) {}
        }
        if (worker != null) { worker.quitSafely(); worker = null; }
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        rootStatus = "off";
    }

    @Override
    public void onDestroy() {
        AppLog.i("Service stopped");
        shutdown();
        inst = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------ notification

    String statusLine() {
        if (net == null || server == null) return "starting...";
        StringBuilder sb = new StringBuilder();
        sb.append(net.vpn != null ? "VPN " + net.vpnIface : (Prefs.policy() == Prefs.POLICY_VPN_ONLY ? "NO VPN - blocking" : "no VPN (direct)"));
        List<Net.IfaceAddr> a = net.addrs();
        for (Net.IfaceAddr x : a) if (x.likelyHotspot) { sb.append("  |  ").append(x.ip.getHostAddress()).append(':').append(Prefs.port()); break; }
        sb.append("  |  ").append(server.activeSessions()).append(" conn");
        return sb.toString();
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "VPN sharing", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, ProxyActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, ProxyService.class).setAction(ACT_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int icon = getResources().getIdentifier("ic_tile", "drawable", getPackageName());
        if (icon == 0) icon = android.R.drawable.stat_sys_data_bluetooth;
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setContentTitle("VPN Forwarder is sharing")
                .setContentText(text)
                .setSmallIcon(icon)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, icon), "Stop", stopPi).build());
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification(statusLine()));
        } catch (Throwable ignored) {}
    }
}
