package com.thegreen.vpnfwd;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

public class AdvancedActivity extends Activity {

    private static final int BG = 0xFF0F172A, CARD = 0xFF1E293B, TXT = 0xFFE2E8F0, MUTED = 0xFF94A3B8,
            OK = 0xFF22D3A6, BAD = 0xFFF87171, WARN = 0xFFFBBF24, FIELD = 0xFF0B1220;

    private final Handler h = new Handler();
    private Net uiNet;
    private LinearLayout root, addrBox;
    private Button btnMain;
    private TextView tvState, tvVpn, tvUp, tvHot, tvClients, tvTraffic, tvRoot, tvLog, tvHs, tvNative;
    private String lastAddrKey = "";
    private WifiManager.LocalOnlyHotspotReservation reservation;
    private boolean askedNotif;

    // ------------------------------------------------------------------ small UI helpers

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private LinearLayout card(String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(round(CARD, 16));
        c.addView(text(title, 15, OK, true));
        root.addView(c, lp(12));
        return c;
    }

    private Button button(String label, int bg, int fg, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setBackground(round(bg, 12));
        b.setOnClickListener(l);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        return b;
    }

    private Switch sw(LinearLayout parent, String label, String sub, boolean cur, final String key, final Runnable after) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        Switch s = new Switch(this);
        s.setText(label);
        s.setTextColor(TXT);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        s.setChecked(cur);
        s.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                Prefs.setBool(key, v);
                if (after != null) after.run();
            }
        });
        row.addView(s);
        if (sub != null) {
            TextView t = text(sub, 12, MUTED, false);
            t.setPadding(0, dp(2), 0, 0);
            row.addView(t);
        }
        parent.addView(row, lp(10));
        return s;
    }

    private EditText numberField(String hint, int value) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(value));
        e.setHint(hint);
        e.setTextColor(TXT);
        e.setHintTextColor(MUTED);
        e.setBackground(round(FIELD, 10));
        e.setPadding(dp(12), dp(8), dp(12), dp(8));
        e.setSingleLine(true);
        return e;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void copy(String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("proxy", s));
        toast("Copied: " + s);
    }

    private static String human(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format("%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format("%.1f MB", b / 1048576.0);
        return String.format("%.2f GB", b / 1073741824.0);
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        uiNet = new Net(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(24), dp(16), dp(32));
        sv.addView(root);
        setContentView(sv);

        buildHeader();
        buildStatusCard();
        buildConnectCard();
        buildSettingsCard();
        buildHotspotCard();
        buildToolsCard();
        buildLogCard();
        tick.run();
    }

    @Override protected void onResume() { super.onResume(); h.removeCallbacks(tick); h.post(tick); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); }

    @Override
    protected void onDestroy() {
        h.removeCallbacks(tick);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ sections

    private void buildHeader() {
        root.addView(text("VPN Forwarder", 26, TXT, true));
        TextView sub = text("Share your phone's VPN with the PC on your hotspot", 13, MUTED, false);
        root.addView(sub);

        tvState = text("", 14, MUTED, false);
        btnMain = button("START SHARING", OK, 0xFF06241C, new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        btnMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btnMain.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams p = lp(18);
        p.height = dp(64);
        root.addView(btnMain, p);
        tvState.setGravity(Gravity.CENTER);
        root.addView(tvState, lp(8));
    }

    private void buildStatusCard() {
        LinearLayout c = card("Status");
        tvVpn = text("", 14, TXT, false);
        tvUp = text("", 13, MUTED, false);
        tvHot = text("", 14, TXT, false);
        tvClients = text("", 13, MUTED, false);
        tvTraffic = text("", 13, MUTED, false);
        tvRoot = text("", 13, MUTED, false);
        c.addView(tvVpn, lp(10));
        c.addView(tvUp, lp(2));
        c.addView(tvHot, lp(8));
        c.addView(tvClients, lp(8));
        c.addView(tvTraffic, lp(4));
        c.addView(tvRoot, lp(4));
    }

    private void buildConnectCard() {
        LinearLayout c = card("Connect your PC");
        TextView t = text("Tap an address to copy it. Easiest on Windows: open the setup page below in the PC's browser "
                + "and run the downloaded .bat once. After that, the PC follows whatever VPN the phone is on.", 12, MUTED, false);
        c.addView(t, lp(6));
        addrBox = new LinearLayout(this);
        addrBox.setOrientation(LinearLayout.VERTICAL);
        c.addView(addrBox, lp(6));
    }

    private void buildSettingsCard() {
        LinearLayout c = card("Settings");

        c.addView(text("When there is no VPN", 13, TXT, true), lp(10));
        RadioGroup rg = new RadioGroup(this);
        String[] names = {
                "Auto: use the VPN when it's on, plain hotspot when it's off",
                "VPN only (kill switch): block everything if the VPN drops",
                "Direct: ignore the VPN, just be a hotspot proxy" };
        for (int k = 0; k < names.length; k++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(names[k]);
            rb.setTextColor(TXT);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            rb.setId(100 + k);
            rg.addView(rb);
        }
        rg.check(100 + Prefs.policy());
        rg.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup g, int id) { Prefs.setInt("policy", id - 100); }
        });
        c.addView(rg, lp(2));

        LinearLayout nums = new LinearLayout(this);
        nums.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout a = new LinearLayout(this); a.setOrientation(LinearLayout.VERTICAL);
        LinearLayout g2 = new LinearLayout(this); g2.setOrientation(LinearLayout.VERTICAL);
        a.addView(text("Port", 12, MUTED, false));
        final EditText port = numberField("8282", Prefs.port());
        a.addView(port);
        g2.addView(text("VPN-swap grace (s)", 12, MUTED, false));
        final EditText grace = numberField("6", Prefs.graceSec());
        g2.addView(grace);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = dp(8);
        nums.addView(a, half);
        nums.addView(g2, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(nums, lp(12));
        c.addView(text("Grace = how long new connections wait for a VPN that is being switched, before falling back (Auto) or giving up (VPN only).",
                11, MUTED, false), lp(4));
        c.addView(button("Apply port / grace", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    int p = Integer.parseInt(port.getText().toString().trim());
                    int g = Integer.parseInt(grace.getText().toString().trim());
                    if (p < 1024 || p > 65535) { toast("Port must be 1024-65535"); return; }
                    if (g < 0 || g > 60) { toast("Grace must be 0-60"); return; }
                    boolean portChanged = p != Prefs.port();
                    Prefs.setInt("port", p);
                    Prefs.setInt("grace", g);
                    toast("Saved");
                    if (portChanged && ProxyService.isRunning()) restartService();
                } catch (NumberFormatException e) { toast("Enter numbers"); }
            }
        }), lp(8));

        sw(c, "UDP / QUIC / DNS over SOCKS5", "Needed by games, calls, HTTP/3. Apps that only speak HTTP ignore it.", Prefs.udp(), "udp", null);
        sw(c, "Only accept LAN clients", "Keeps strangers on the internet from using your proxy. Leave on.", Prefs.privateOnly(), "privonly", null);
        sw(c, "Device-bound listener (troubleshooting)",
                "Turn on if the PC connects but nothing loads while the VPN is on (replies get pulled into the tunnel). Needs Android 12+; "
                        + "falls back by itself if the kernel refuses.", Prefs.strictBind(), "strict", null);

        c.addView(text("Root (optional): no proxy needed on the PC", 13, TXT, true), lp(18));
        sw(c, "Transparent hotspot -> VPN routing",
                "Needs a rooted phone. Routes the hotspot straight into the VPN tunnel with NAT, so the PC needs no proxy settings at all "
                        + "and every app/game on it uses the VPN. Applies and re-applies by itself when the VPN changes.",
                Prefs.root(), "root", null);
        sw(c, "Send client DNS through the VPN", null, Prefs.dnsRedirect(), "dnsredir", null);
        sw(c, "Block IPv6 from clients (stops leaks)", null, Prefs.blockV6(), "blockv6", null);
    }

    private void buildHotspotCard() {
        LinearLayout c = card("Hotspot");
        c.addView(text("Turn on your normal hotspot, then connect the PC to it. Then start sharing here (order doesn't matter).", 12, MUTED, false), lp(6));
        c.addView(button("Open system hotspot settings", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) { openHotspotSettings(); }
        }), lp(8));
        c.addView(button("Start / stop built-in private hotspot", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) { toggleLocalHotspot(); }
        }), lp(8));
        tvHs = text("Built-in hotspot: off. It has no internet of its own, so devices on it can ONLY reach the web through "
                + "the VPN proxy: a built-in kill switch (set the proxy on the PC).", 12, MUTED, false);
        c.addView(tvHs, lp(6));
    }

    private void buildToolsCard() {
        LinearLayout c = card("Tools");
        c.addView(button("Run diagnostics (VPN / leak / proxy test)", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) { diagnostics(); }
        }), lp(8));
        c.addView(button("Keep alive in background (battery)", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) { batteryExempt(); }
        }), lp(8));
        c.addView(button("Copy log", FIELD, OK, new View.OnClickListener() {
            @Override public void onClick(View v) { copy(AppLog.dump(300)); }
        }), lp(8));
        tvNative = text(Native.describe(), 11, MUTED, false);
        c.addView(tvNative, lp(8));
    }

    private void buildLogCard() {
        LinearLayout c = card("Live log");
        tvLog = text("", 11, MUTED, false);
        tvLog.setTypeface(Typeface.MONOSPACE);
        c.addView(tvLog, lp(6));
    }

    // ------------------------------------------------------------------ actions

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
        h.postDelayed(tick, 500);
    }

    private void restartService() {
        startForegroundService(new Intent(this, ProxyService.class).setAction(ProxyService.ACT_RESTART));
    }

    private void openHotspotSettings() {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName("com.android.settings", "com.android.settings.TetherSettings"));
            startActivity(i);
        } catch (Throwable t) {
            try { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); }
            catch (Throwable t2) { toast("Open Settings > Network > Hotspot manually"); }
        }
    }

    private void batteryExempt() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm.isIgnoringBatteryOptimizations(getPackageName())) { toast("Already unrestricted"); return; }
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Throwable ignored) {}
        }
    }

    // ---- built-in local-only hotspot

    private void toggleLocalHotspot() {
        if (reservation != null) {
            try { reservation.close(); } catch (Throwable ignored) {}
            reservation = null;
            tvHs.setText("Built-in hotspot: off");
            return;
        }
        String perm = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { perm }, 2);
            return;
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            tvHs.setText("Starting built-in hotspot...");
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                    reservation = r;
                    String ssid = "?", pass = "?";
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            SoftApConfiguration sc = r.getSoftApConfiguration();
                            ssid = sc.getSsid();
                            if (ssid == null && Build.VERSION.SDK_INT >= 33 && sc.getWifiSsid() != null) ssid = sc.getWifiSsid().toString().replace("\"", "");
                            pass = sc.getPassphrase();
                        } else {
                            WifiConfiguration wc = r.getWifiConfiguration();
                            ssid = wc.SSID;
                            pass = wc.preSharedKey;
                        }
                    } catch (Throwable ignored) {}
                    tvHs.setText("Built-in hotspot ON\nWi-Fi name: " + ssid + "\nPassword: " + pass
                            + "\nStart sharing, join this Wi-Fi from the PC, then use the proxy address shown above.");
                }
                @Override public void onStopped() { reservation = null; tvHs.setText("Built-in hotspot: stopped"); }
                @Override public void onFailed(int reason) {
                    tvHs.setText("Built-in hotspot failed (code " + reason + "). Turn off the normal hotspot and make sure Location is on, then retry.");
                }
            }, h);
        } catch (Throwable t) {
            tvHs.setText("Built-in hotspot unavailable: " + t.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 2 && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) toggleLocalHotspot();
    }

    // ------------------------------------------------------------------ diagnostics

    private void diagnostics() {
        toast("Running checks...");
        new Thread(new Runnable() {
            @Override public void run() {
                final StringBuilder sb = new StringBuilder();
                uiNet.refresh();
                boolean vpn = uiNet.vpn != null;
                sb.append("VPN: ").append(vpn ? "found on " + uiNet.vpnIface + ", DNS " + uiNet.vpnDns : "NOT visible to this app").append('\n');
                sb.append("Normal network: ").append(uiNet.upstreamDesc).append('\n');

                String vip = vpn ? Net.publicIp(uiNet.vpn) : null;
                String dip = Net.publicIp(uiNet.upstream);
                sb.append("\nPublic IP through the VPN: ").append(vip != null ? vip : (vpn ? "no answer" : "-")).append('\n');
                sb.append("Public IP on the normal network: ").append(dip != null ? dip : "no answer").append('\n');
                if (!vpn) sb.append("-> No VPN seen. Start your VPN app. If it IS connected, it probably excludes this app (per-app / split tunnel list): include VPN Forwarder.\n");
                else if (vip == null) sb.append("-> The VPN is up but has no internet right now.\n");
                else if (dip != null && vip.equals(dip)) sb.append("-> SAME IP: the VPN is not carrying this app's traffic. Make sure this app is not excluded in the VPN app.\n");
                else sb.append("-> Good: the VPN exit differs from the normal one.\n");

                if (ProxyService.isRunning()) {
                    String via = selfTest(Prefs.port());
                    sb.append("\nThrough the proxy itself (127.0.0.1:").append(Prefs.port()).append("): ").append(via != null ? via : "FAILED").append('\n');
                    if (via != null && vip != null && !via.equals(vip) && vpn) sb.append("-> Proxy exit differs from VPN exit. Check policy / VPN selection.\n");
                    ProxyService s = ProxyService.inst;
                    if (s != null && s.server != null) {
                        sb.append("Listener: ").append(s.server.isListening() ? "up" : "DOWN").append(s.server.bindError != null ? " (" + s.server.bindError + ")" : "").append('\n');
                    }
                } else {
                    sb.append("\n(Start sharing to also test the proxy itself.)\n");
                }

                sb.append("\nInterfaces:\n");
                for (Net.IfaceAddr a : uiNet.addrs())
                    sb.append("  ").append(a.name).append("  ").append(a.ip.getHostAddress()).append('/').append(a.prefix)
                            .append("  ").append(a.kind).append(a.likelyHotspot ? "  <- hotspot" : "").append('\n');
                sb.append("\nRoot mode: ").append(ProxyService.rootStatus).append('\n');
                sb.append(Native.describe()).append('\n');
                sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append("), ")
                        .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        new AlertDialog.Builder(AdvancedActivity.this)
                                .setTitle("Diagnostics")
                                .setMessage(sb.toString())
                                .setPositiveButton("OK", null)
                                .setNeutralButton("Copy", new android.content.DialogInterface.OnClickListener() {
                                    @Override public void onClick(android.content.DialogInterface d, int w) { copy(sb.toString()); }
                                })
                                .show();
                    }
                });
            }
        }).start();
    }

    /** Fetch our public IP by going through our own proxy on loopback. */
    private static String selfTest(int port) {
        Socket s = null;
        try {
            s = new Socket("127.0.0.1", port);
            s.setSoTimeout(12000);
            s.getOutputStream().write(("GET http://api.ipify.org/ HTTP/1.1\r\nHost: api.ipify.org\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
            InputStream in = s.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[2048];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            String all = bo.toString("UTF-8");
            int i = all.indexOf("\r\n\r\n");
            String body = i >= 0 ? all.substring(i + 4).trim() : all.trim();
            if (all.startsWith("HTTP/1.1 503")) return "blocked by kill switch (no VPN)";
            return body.length() > 0 && body.length() < 60 ? body : null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ live refresh

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try { refreshUi(); } catch (Throwable t) { AppLog.i("ui error: " + t); }
            h.postDelayed(this, 1000);
        }
    };

    private void refreshUi() {
        uiNet.refresh();
        boolean run = ProxyService.isRunning();
        ProxyService svc = ProxyService.inst;
        ProxyServer srv = svc != null ? svc.server : null;

        btnMain.setText(run ? "STOP SHARING" : "START SHARING");
        btnMain.setBackground(round(run ? BAD : OK, 16));
        btnMain.setTextColor(run ? Color.WHITE : 0xFF06241C);

        if (!run) { tvState.setText("Sharing is OFF"); tvState.setTextColor(MUTED); }
        else if (srv != null && srv.isListening()) { tvState.setText("Sharing is ON - listening on port " + Prefs.port()); tvState.setTextColor(OK); }
        else { tvState.setText("Starting listener..." + (srv != null && srv.bindError != null ? " (" + srv.bindError + ")" : "")); tvState.setTextColor(WARN); }

        boolean vpn = uiNet.vpn != null;
        tvVpn.setText(vpn ? "VPN: connected (" + uiNet.vpnIface + ")" : "VPN: not detected");
        tvVpn.setTextColor(vpn ? OK : WARN);
        tvUp.setText("Normal network: " + uiNet.upstreamDesc);

        // hotspot addresses
        List<Net.IfaceAddr> all = uiNet.addrs();
        ArrayList<Net.IfaceAddr> hot = new ArrayList<Net.IfaceAddr>();
        ArrayList<Net.IfaceAddr> lan = new ArrayList<Net.IfaceAddr>();
        for (Net.IfaceAddr a : all) {
            if (a.likelyHotspot) hot.add(a);
            else if (a.ip.isSiteLocalAddress() && !a.kind.equals("VPN") && !a.kind.equals("CELL")) lan.add(a);
        }
        if (hot.isEmpty()) { tvHot.setText("Hotspot: not detected (turn it on)"); tvHot.setTextColor(WARN); }
        else {
            StringBuilder sb = new StringBuilder("Hotspot: ");
            for (int k = 0; k < hot.size(); k++) sb.append(k > 0 ? ", " : "").append(hot.get(k).name).append(' ').append(hot.get(k).ip.getHostAddress());
            tvHot.setText(sb.toString());
            tvHot.setTextColor(OK);
        }

        // client list + traffic
        if (srv != null) {
            List<String[]> cl = srv.clientSnapshot();
            StringBuilder sb = new StringBuilder();
            sb.append(cl.size()).append(" client(s)  -  ").append(srv.activeSessions()).append(" open connection(s)");
            for (String[] c : cl) sb.append("\n  ").append(c[0]).append("   ").append(c[1]).append(" conn   ").append(human(Long.parseLong(c[2])));
            tvClients.setText(sb.toString());
            tvTraffic.setText("Total: down " + human(srv.bytesToClients.get()) + "  /  up " + human(srv.bytesFromClients.get())
                    + "  /  " + srv.totalConns.get() + " connections"
                    + (srv.strictInfo.length() > 0 ? "\nListener: " + srv.strictInfo : ""));
        } else {
            tvClients.setText("No clients");
            tvTraffic.setText("");
        }
        tvRoot.setText("Root routing: " + (Prefs.root() ? ProxyService.rootStatus : "off"));

        // address rows (rebuild only when the set changes)
        ArrayList<Net.IfaceAddr> show = hot.isEmpty() ? lan : hot;
        StringBuilder key = new StringBuilder();
        for (Net.IfaceAddr a : show) key.append(a.ip.getHostAddress());
        key.append(Prefs.port());
        if (!key.toString().equals(lastAddrKey)) {
            lastAddrKey = key.toString();
            addrBox.removeAllViews();
            if (show.isEmpty()) {
                addrBox.addView(text("No hotspot / LAN address yet. Turn on the hotspot (or join Wi-Fi).", 13, WARN, false));
            }
            for (Net.IfaceAddr a : show) {
                final String hp = a.ip.getHostAddress() + ":" + Prefs.port();
                addrBox.addView(addrRow("Proxy (HTTP / HTTPS / SOCKS5)", hp, hp), lp(8));
                addrBox.addView(addrRow("Auto-config script", "http://" + hp + "/proxy.pac", "http://" + hp + "/proxy.pac"), lp(6));
                addrBox.addView(addrRow("Windows one-click setup page", "http://" + hp + "/", "http://" + hp + "/"), lp(6));
            }
        }

        tvLog.setText(AppLog.dump(30));
        if (reservation == null && tvHs != null && tvHs.getText().toString().startsWith("Starting")) { /* waiting */ }
    }

    private View addrRow(String label, String shown, final String copyText) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(dp(12), dp(8), dp(12), dp(8));
        r.setBackground(round(FIELD, 10));
        r.addView(text(label, 11, MUTED, false));
        TextView v = text(shown, 15, TXT, true);
        v.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        r.addView(v);
        r.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) { copy(copyText); }
        });
        return r;
    }
}
