package com.thegreen.vpnfwd;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/** The whole app in one screen: one button. Everything else lives under "Advanced". */
public class ProxyActivity extends Activity {
    private static final int BG = 0xFF0F172A, MUTED = 0xFF94A3B8, TXT = 0xFFE2E8F0,
            OK = 0xFF22D3A6, BAD = 0xFFEF4444, WARN = 0xFFFBBF24;

    private final Handler h = new Handler();
    private Net net;
    private Button big, hotspotBtn;
    private TextView tHot, tVpn, tPc, tHint;
    private boolean askedNotif;

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable round(int c, int r) {
        GradientDrawable g = new GradientDrawable(); g.setColor(c); g.setCornerRadius(dp(r)); return g;
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        net = new Net(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(24));
        setContentView(root);

        root.addView(tv("VPN Forwarder", 26, TXT, true), lp(0));
        root.addView(tv("Share your phone's VPN with your PC", 14, MUTED, false), lp(4));

        big = new Button(this);
        big.setAllCaps(false);
        big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        big.setTypeface(Typeface.DEFAULT_BOLD);
        big.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { toggle(); } });
        LinearLayout.LayoutParams bp = lp(36);
        bp.height = dp(130);
        root.addView(big, bp);

        tHot = tv("", 16, TXT, false);
        tVpn = tv("", 16, TXT, false);
        tPc = tv("", 16, TXT, false);
        root.addView(tHot, lp(32));
        hotspotBtn = new Button(this);
        hotspotBtn.setAllCaps(false);
        hotspotBtn.setText("Open hotspot settings");
        hotspotBtn.setTextColor(OK);
        hotspotBtn.setBackground(round(0xFF1E293B, 12));
        hotspotBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { openHotspot(); } });
        root.addView(hotspotBtn, lp(8));
        root.addView(tVpn, lp(16));
        root.addView(tPc, lp(16));

        tHint = tv("", 14, MUTED, false);
        root.addView(tHint, lp(20));

        TextView adv = tv("Advanced", 13, MUTED, false);
        adv.setPadding(dp(16), dp(16), dp(16), dp(16));
        adv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(ProxyActivity.this, AdvancedActivity.class)); }
        });
        LinearLayout.LayoutParams ap = lp(0);
        ap.topMargin = dp(12);
        root.addView(adv, ap);
        tick.run();
    }

    @Override protected void onResume() { super.onResume(); h.removeCallbacks(tick); h.post(tick); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); }

    private void toggle() {
        if (ProxyService.isRunning()) {
            startService(new Intent(this, ProxyService.class).setAction(ProxyService.ACT_STOP));
        } else {
            if (Build.VERSION.SDK_INT >= 33 && !askedNotif
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                askedNotif = true;
                requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 1);
            }
            startForegroundService(new Intent(this, ProxyService.class));
        }
        h.postDelayed(tick, 400);
    }

    private void openHotspot() {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName("com.android.settings", "com.android.settings.TetherSettings"));
            startActivity(i);
        } catch (Throwable t) {
            try { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); } catch (Throwable ignored) {}
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try { update(); } catch (Throwable t) { AppLog.i("ui: " + t); }
            h.postDelayed(this, 1000);
        }
    };

    private void update() {
        net.refresh();
        boolean run = ProxyService.isRunning();
        big.setText(run ? "STOP" : "START");
        big.setTextColor(Color.WHITE);
        big.setBackground(round(run ? BAD : OK, 28));
        if (!run) big.setTextColor(0xFF06241C);

        String hotIp = null;
        List<Net.IfaceAddr> all = net.addrs();
        for (Net.IfaceAddr a : all) if (a.likelyHotspot) { hotIp = a.ip.getHostAddress(); break; }
        if (hotIp != null) { tHot.setText("Hotspot: ON"); tHot.setTextColor(OK); hotspotBtn.setVisibility(View.GONE); }
        else { tHot.setText("Hotspot: OFF - turn it on"); tHot.setTextColor(WARN); hotspotBtn.setVisibility(View.VISIBLE); }

        boolean vpn = net.vpn != null;
        tVpn.setText(vpn ? "VPN: connected" : "VPN: not connected (turn on your VPN app)");
        tVpn.setTextColor(vpn ? OK : WARN);

        ProxyService s = ProxyService.inst;
        int clients = 0;
        if (run && s != null && s.server != null) clients = s.server.clientSnapshot().size();
        tPc.setText(run ? (clients > 0 ? "Connected devices: " + clients : "Waiting for your PC...") : "");
        tPc.setTextColor(clients > 0 ? OK : MUTED);

        if (!run) tHint.setText("1. Turn on your phone hotspot\n2. Press START\n3. On your PC open \"VPN Forwarder PC\" and press TURN ON");
        else tHint.setText("Now on your PC: open \"VPN Forwarder PC\" and press TURN ON.\nSwitch VPNs here any time - the PC follows.");
    }
}
