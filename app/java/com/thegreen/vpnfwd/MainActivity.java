package com.thegreen.vpnfwd;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Home screen. Guides the one-time setup (Shizuku fork + Shizzi, both bundled), then becomes a plain
 * START / STOP SHARING screen that drives Shizzi through its official automation intents.
 */
public class MainActivity extends Activity {
    private static final int BG = 0xFF0F172A, CARD = 0xFF1E293B, MUTED = 0xFF94A3B8, TXT = 0xFFE2E8F0,
            OK = 0xFF22D3A6, BAD = 0xFFEF4444, WARN = 0xFFFBBF24;
    private static final String SHIZZI_RX = "dev.shizzi.AutomationReceiver";
    private static final String A_START = "dev.shizzi.action.START", A_STOP = "dev.shizzi.action.STOP",
            A_QUERY = "dev.shizzi.action.QUERY_STATUS", A_RESULT = "dev.shizzi.action.SESSION_RESULT";

    private final Handler h = new Handler();
    private Net net;
    private Button big, second, kill;
    private TextView t1, t2, t3, hint, link1, link2, title;
    private int mode;                       // 0 install steps, 1 need token, 2 control
    // last answer from Shizzi
    private boolean gotResult, accepted = true, active;
    private String status = "", detail = "", error = "", refusal = "";
    private int clients;
    private boolean autoTried;           // auto-start once per time the app is opened
    private long pendingUntil;              // "working..." window after a command

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }
    private GradientDrawable round(int c, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(c); g.setCornerRadius(dp(r)); return g; }
    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top); return p;
    }
    private TextView tv(String s, int sp, int color, boolean bold, int grav) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); t.setTextColor(color); t.setGravity(grav);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        net = new Net(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(44), dp(24), dp(24));
        sv.addView(root);
        setContentView(sv);

        title = tv("VPN Forwarder", 26, TXT, true, Gravity.CENTER_HORIZONTAL);
        root.addView(title, lp(0));
        root.addView(tv("Your hotspot devices use your phone's VPN.\nNo proxy, nothing to set on the PC.", 14, MUTED, false, Gravity.CENTER_HORIZONTAL), lp(6));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(round(CARD, 18));
        t1 = tv("", 16, TXT, false, Gravity.START);
        t2 = tv("", 16, TXT, false, Gravity.START);
        t3 = tv("", 16, TXT, false, Gravity.START);
        card.addView(t1); card.addView(t2, lp(12)); card.addView(t3, lp(12));
        root.addView(card, lp(28));

        big = new Button(this);
        big.setAllCaps(false);
        big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        big.setTypeface(Typeface.DEFAULT_BOLD);
        big.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { onBig(); } });
        LinearLayout.LayoutParams bp = lp(24); bp.height = dp(96);
        root.addView(big, bp);

        kill = new Button(this);
        kill.setAllCaps(false);
        kill.setText("Kill app");
        kill.setTextColor(0xFFF87171);
        kill.setBackground(round(CARD, 14));
        kill.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { killApp(); } });
        root.addView(kill, lp(12));

        second = new Button(this);
        second.setAllCaps(false);
        second.setTextColor(OK);
        second.setBackground(round(CARD, 14));
        second.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { onSecond(); } });
        root.addView(second, lp(10));

        hint = tv("", 13, MUTED, false, Gravity.CENTER_HORIZONTAL);
        root.addView(hint, lp(20));

        link1 = tv("", 13, MUTED, false, Gravity.CENTER_HORIZONTAL);
        link1.setPadding(dp(12), dp(14), dp(12), dp(14));
        link1.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { onLink1(); } });
        root.addView(link1, lp(8));

        link2 = tv("Use proxy mode instead (no Shizuku)", 13, MUTED, false, Gravity.CENTER_HORIZONTAL);
        link2.setPadding(dp(12), dp(14), dp(12), dp(14));
        link2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, ProxyActivity.class)); }
        });
        root.addView(link2, lp(0));
    }

    // ------------------------------------------------------------------ Shizzi plumbing

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!A_RESULT.equals(i.getAction())) return;
            gotResult = true;
            accepted = i.getBooleanExtra("accepted", true);
            refusal = nz(i.getStringExtra("refusal"));
            active = i.getBooleanExtra("isActive", false);
            status = nz(i.getStringExtra("status"));
            detail = nz(i.getStringExtra("detail"));
            error = nz(i.getStringExtra("error"));
            clients = i.getIntExtra("clientCount", 0);
            if (!status.equals("LOADING")) pendingUntil = 0;
            update();
        }
    };

    private static String nz(String s) { return s == null ? "" : s; }

    private void send(String action) {
        Intent i = new Intent(action)
                .setComponent(new ComponentName(Installer.PKG_SHIZZI, SHIZZI_RX))
                .putExtra("token", Prefs.str("shizzi_token"));
        sendBroadcast(i);
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (mode == 2) send(A_QUERY);
            update();
            h.postDelayed(this, 2500);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(A_RESULT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_EXPORTED); else registerReceiver(rx, f);
        h.removeCallbacks(poll);
        h.post(poll);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(poll);
        try { unregisterReceiver(rx); } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ state -> UI

    private boolean hasToken() { return Prefs.str("shizzi_token").length() > 0; }

    private void update() {
        net.refresh();
        boolean a = Installer.installed(this, Installer.PKG_SHIZUKU), c = Installer.installed(this, Installer.PKG_SHIZZI);
        boolean fork = Installer.shizukuIsFixedFork(this), old = a && !fork;
        big.setTextColor(0xFF06241C);
        big.setBackground(round(OK, 28));
        link1.setVisibility(View.GONE);
        second.setVisibility(View.GONE);

        if (!(a && fork && c)) {                       // ---------- mode 0: install steps
            mode = 0;
            t1.setVisibility(View.VISIBLE); t2.setVisibility(View.VISIBLE); t3.setVisibility(View.VISIBLE);
            t1.setText((a && fork ? "\u2705  " : "\u2B1C  ") + (old ? "Shizuku: old version, must be replaced" : "Shizuku installed"));
            t2.setText("\u2B1C  Shizuku started (USB script, once per reboot)");
            t3.setText((c ? "\u2705  " : "\u2B1C  ") + "Shizzi installed");
            if (old) {
                big.setText("1. REPLACE SHIZUKU\n(fixes Xiaomi)");
                hint.setText("Android needs the old one removed first: tap, confirm Uninstall, come back and tap again.");
            } else if (!a) {
                big.setText("1. INSTALL SHIZUKU");
                hint.setText("It gives the next app the one permission Android normally hides.");
            } else {
                big.setText("2. INSTALL SHIZZI");
                hint.setText("Open-source app that makes your hotspot use the VPN.");
            }
            return;
        }

        if (!hasToken()) {                              // ---------- mode 1: link Shizzi once
            mode = 1;
            t1.setVisibility(View.VISIBLE); t2.setVisibility(View.VISIBLE); t3.setVisibility(View.VISIBLE);
            t1.setText("\u2705  Shizuku + Shizzi installed");
            t2.setText("\u27A1\uFE0F  Start Shizuku (USB script) and allow it in Shizzi");
            t3.setText("\u27A1\uFE0F  Link Shizzi once (below)");
            big.setText("PASTE SHIZZI TOKEN\n(after you copied it)");
            second.setVisibility(View.VISIBLE);
            second.setText("Open Shizzi to get the token");
            hint.setText("One time only:\nShizzi \u203A Settings \u203A Advanced \u203A Automation = ON, and Permissions \u203A Background activity.\n"
                    + "Tap the token card there (it copies), come back here and press the big button.");
            link1.setVisibility(View.VISIBLE);
            link1.setText("Open Shizuku");
            return;
        }

        // ---------- mode 2: the real control screen
        mode = 2;
        t1.setVisibility(View.VISIBLE); t2.setVisibility(View.VISIBLE); t3.setVisibility(View.GONE);
        boolean vpn = net.vpn != null;
        boolean working = System.currentTimeMillis() < pendingUntil || status.equals("LOADING");
        int col = TXT;
        String s1;
        if (!gotResult) s1 = "\u23F3  Asking Shizzi...";
        else if (!accepted) { s1 = "\u26A0\uFE0F  Shizzi refused the token. Copy it again from Shizzi."; col = WARN; }
        else if (status.equals("ERROR")) { s1 = "\u26A0\uFE0F  " + (error.length() > 0 ? error : detail); col = WARN; }
        else if (working) s1 = "\u23F3  Working...";
        else if (active) { s1 = "\u2705  SHARING ON  -  " + clients + " device" + (clients == 1 ? "" : "s"); col = OK; }
        else s1 = "\u26AA  Sharing is off";
        t1.setText(s1); t1.setTextColor(col);
        if (!autoTried && gotResult && accepted && !active && !status.equals("LOADING")) {
            autoTried = true;
            AppLog.i("App opened and sharing is off - starting it");
            pendingUntil = System.currentTimeMillis() + 15000;
            Prefs.setBool("want_sharing", true);
            startForegroundService(new Intent(this, KeepService.class));
            send(A_START);
            h.postDelayed(new Runnable() { @Override public void run() { send(A_QUERY); } }, 1500);
            h.postDelayed(new Runnable() { @Override public void run() { send(A_QUERY); } }, 4000);
        }
        boolean shizziBg = false;
        try { shizziBg = ((android.os.PowerManager) getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(Installer.PKG_SHIZZI); } catch (Throwable ignored) {}
        if (!shizziBg) {
            t3.setVisibility(View.VISIBLE);
            t3.setTextColor(WARN);
            t3.setText("\u26A0\uFE0F  Auto-restart can't work yet: Shizzi isn't allowed to run in the background. Tap here, find Shizzi, choose \"Don't optimize\" / \"No restrictions\". Also in Shizzi: Settings \u203A Permissions \u203A Background activity.");
            t3.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                    catch (Throwable t) { launch(Installer.PKG_SHIZZI); }
                }
            });
        } else { t3.setOnClickListener(null); }
        t2.setText(vpn ? "\uD83D\uDD12  VPN connected - hotspot uses it" : "\u26A0\uFE0F  No VPN on the phone (sharing works, without a VPN)");
        t2.setTextColor(vpn ? OK : MUTED);

        if (active) { big.setText("STOP SHARING"); big.setTextColor(0xFFFFFFFF); big.setBackground(round(BAD, 28)); }
        else big.setText("START SHARING");
        hint.setText(active ? "Connect your PC to the hotspot. Switch VPNs any time."
                : "Starts the hotspot and routes it through your VPN.\nIf it errors: start Shizuku again with the USB script.");
        link1.setVisibility(View.VISIBLE);
        link1.setText("Setup / re-link Shizzi");
    }

    private void onBig() {
        if (mode == 0) {
            boolean a = Installer.installed(this, Installer.PKG_SHIZUKU);
            if (a && !Installer.shizukuIsFixedFork(this)) startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + Installer.PKG_SHIZUKU)));
            else if (!a) { if (Installer.install(this, "shizuku.apk")) toast("Confirm the install, then come back here"); }
            else if (Installer.install(this, "shizzi.apk")) toast("Confirm the install, then come back here");
        } else if (mode == 1) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            String t = "";
            try {
                ClipData d = cm.getPrimaryClip();
                if (d != null && d.getItemCount() > 0) t = String.valueOf(d.getItemAt(0).coerceToText(this)).trim();
            } catch (Throwable ignored) {}
            if (t.length() < 8 || t.length() > 200 || t.contains(" ") || t.contains("\n")) {
                toast("Nothing usable copied. In Shizzi tap the token card first, then press this again.");
                return;
            }
            Prefs.setStr("shizzi_token", t);
            gotResult = false;
            toast("Linked!");
            update();
        } else {
            pendingUntil = System.currentTimeMillis() + 15000;
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                if (!active && !pm.isIgnoringBatteryOptimizations(getPackageName()))
                    startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) {}
            boolean stopping = active;
            Prefs.setBool("want_sharing", !stopping);
            if (stopping) startService(new Intent(this, KeepService.class).setAction(KeepService.ACT_STOP));
            else startForegroundService(new Intent(this, KeepService.class));
            send(stopping ? A_STOP : A_START);
            h.postDelayed(new Runnable() { @Override public void run() { send(A_QUERY); } }, 1500);
            h.postDelayed(new Runnable() { @Override public void run() { send(A_QUERY); } }, 4000);
            update();
        }
    }

    /** Closes ONLY this app (and its background helpers). Shizzi and Shizuku are left running. */
    private void killApp() {
        Prefs.setBool("want_sharing", false);
        stopService(new Intent(this, KeepService.class));
        stopService(new Intent(this, ProxyService.class));
        finishAndRemoveTask();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(0);
            }
        }, 400);
    }

    private void onSecond() { launch(Installer.PKG_SHIZZI); }

    private void onLink1() {
        if (mode == 1) launch(Installer.PKG_SHIZUKU);
        else { Prefs.setStr("shizzi_token", ""); gotResult = false; update(); launch(Installer.PKG_SHIZZI); }
    }

    private void launch(String pkg) {
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) startActivity(i); else toast("Not installed yet");
    }
}
