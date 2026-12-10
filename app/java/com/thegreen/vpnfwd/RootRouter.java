package com.thegreen.vpnfwd;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * OPTIONAL transparent mode (needs root).
 *
 * Android's tethering stack forwards hotspot packets straight to the mobile/Wi-Fi
 * upstream and never into a VpnService tunnel. With root we can fix that in the
 * kernel, the same way the open-source "VPN Hotspot" (Mygod) project does:
 *
 *   1. policy routing: packets arriving from the hotspot interface use a private
 *      routing table whose default route is the VPN's tun interface
 *   2. NAT: masquerade them out of the tun interface
 *   3. FORWARD: allow hotspot <-> tun in the firewall
 *   4. DNS: redirect client DNS to the VPN's resolver (no DNS leak)
 *   5. MSS clamp so big TLS packets fit through the tunnel
 *   6. optional IPv6 block (v6 would bypass the tunnel)
 *
 * Everything lives in our own chains (VPNHS_*) and ip rules (priority 9000/9001)
 * so "clear" removes exactly what we added and nothing else.
 */
final class RootRouter {
    static final String TABLE = "6161";

    volatile String lastResult = "";
    volatile boolean applied = false;
    volatile String appliedKey = "";

    /** Run a script in a root shell. Returns combined output; throws if su is unavailable. */
    static String su(String script, int timeoutSec) throws IOException {
        Process p = new ProcessBuilder("su").redirectErrorStream(true).start();
        OutputStream os = p.getOutputStream();
        os.write((script + "\nexit\n").getBytes("UTF-8"));
        os.flush();
        os.close();
        final InputStream is = p.getInputStream();
        final ByteArrayOutputStream bo = new ByteArrayOutputStream();
        Thread rd = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) > 0) bo.write(b, 0, n);
                } catch (IOException ignored) {}
            }
        });
        rd.start();
        try {
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroy();
                throw new IOException("root shell timed out (did you miss the Superuser prompt?)");
            }
            rd.join(1500);
        } catch (InterruptedException e) {
            p.destroy();
        }
        return bo.toString("UTF-8");
    }

    static boolean hasRoot() {
        try { return su("id", 20).contains("uid=0"); } catch (Throwable t) { return false; }
    }

    /** Stable fingerprint of the inputs, so we only re-apply when something really changed. */
    static String key(String vpnIface, List<Net.IfaceAddr> downs, List<InetAddress> dns) {
        StringBuilder sb = new StringBuilder(vpnIface).append('|');
        for (Net.IfaceAddr a : downs) sb.append(a.name).append('=').append(a.subnet()).append(',');
        sb.append('|');
        for (InetAddress d : dns) sb.append(d.getHostAddress()).append(',');
        sb.append(Prefs.dnsRedirect()).append(Prefs.blockV6());
        return sb.toString();
    }

    private static String cleanupBlock() {
        return ""
            + "while ip rule del priority 9000 2>/dev/null; do :; done\n"
            + "while ip rule del priority 9001 2>/dev/null; do :; done\n"
            + "ip route flush table " + TABLE + " 2>/dev/null\n"
            + "while $IPT -D FORWARD -j VPNHS_FWD 2>/dev/null; do :; done\n"
            + "$IPT -F VPNHS_FWD 2>/dev/null; $IPT -X VPNHS_FWD 2>/dev/null\n"
            + "while $IPT -t nat -D POSTROUTING -j VPNHS_NAT 2>/dev/null; do :; done\n"
            + "$IPT -t nat -F VPNHS_NAT 2>/dev/null; $IPT -t nat -X VPNHS_NAT 2>/dev/null\n"
            + "while $IPT -t nat -D PREROUTING -j VPNHS_DNS 2>/dev/null; do :; done\n"
            + "$IPT -t nat -F VPNHS_DNS 2>/dev/null; $IPT -t nat -X VPNHS_DNS 2>/dev/null\n"
            + "while $IPT -t mangle -D FORWARD -j VPNHS_MSS 2>/dev/null; do :; done\n"
            + "$IPT -t mangle -F VPNHS_MSS 2>/dev/null; $IPT -t mangle -X VPNHS_MSS 2>/dev/null\n"
            + "while $IP6 -D FORWARD -j VPNHS_FWD6 2>/dev/null; do :; done\n"
            + "$IP6 -F VPNHS_FWD6 2>/dev/null; $IP6 -X VPNHS_FWD6 2>/dev/null\n";
    }

    private static String header() {
        return "IPT=iptables; iptables -w -L -n >/dev/null 2>&1 && IPT=\"iptables -w\"\n"
             + "IP6=ip6tables; ip6tables -w -L -n >/dev/null 2>&1 && IP6=\"ip6tables -w\"\n"
             + "r() { \"$@\" 2>&1 || echo \"FAIL: $*\"; }\n";
    }

    synchronized String apply(String vpnIface, List<Net.IfaceAddr> downs, List<InetAddress> dns) {
        if (vpnIface == null || vpnIface.length() == 0 || vpnIface.equals("?")) return "no VPN interface";
        if (downs.isEmpty()) return "no hotspot interface found (turn the hotspot on first)";
        ArrayList<String> seen = new ArrayList<String>();
        StringBuilder s = new StringBuilder(header());
        s.append(cleanupBlock());
        s.append("VPN=").append(vpnIface).append("\n");
        s.append("echo 1 > /proc/sys/net/ipv4/ip_forward\n");
        s.append("echo 0 > /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null\n");
        s.append("echo 0 > /proc/sys/net/ipv4/conf/$VPN/rp_filter 2>/dev/null\n");
        s.append("r ip route add default dev $VPN table ").append(TABLE).append("\n");
        s.append("r $IPT -N VPNHS_FWD\n");
        s.append("r $IPT -I FORWARD 1 -j VPNHS_FWD\n");
        s.append("r $IPT -t nat -N VPNHS_NAT\n");
        s.append("r $IPT -t nat -I POSTROUTING 1 -j VPNHS_NAT\n");
        s.append("r $IPT -t nat -A VPNHS_NAT -o $VPN -j MASQUERADE\n");
        s.append("r $IPT -t mangle -N VPNHS_MSS\n");
        s.append("r $IPT -t mangle -I FORWARD 1 -j VPNHS_MSS\n");
        s.append("r $IPT -t mangle -A VPNHS_MSS -o $VPN -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu\n");
        boolean dnsOn = Prefs.dnsRedirect() && !dns.isEmpty();
        InetAddress v4dns = null;
        for (InetAddress d : dns) if (d.getAddress().length == 4) { v4dns = d; break; }
        dnsOn = dnsOn && v4dns != null;
        if (dnsOn) {
            s.append("r $IPT -t nat -N VPNHS_DNS\n");
            s.append("r $IPT -t nat -I PREROUTING 1 -j VPNHS_DNS\n");
        }
        if (Prefs.blockV6()) {
            s.append("r $IP6 -N VPNHS_FWD6\n");
            s.append("r $IP6 -I FORWARD 1 -j VPNHS_FWD6\n");
        }
        for (Net.IfaceAddr a : downs) {
            if (seen.contains(a.name)) continue;
            seen.add(a.name);
            String d = a.name, sub = a.subnet();
            s.append("echo 0 > /proc/sys/net/ipv4/conf/").append(d).append("/rp_filter 2>/dev/null\n");
            s.append("r ip route add ").append(sub).append(" dev ").append(d).append(" scope link table ").append(TABLE).append("\n");
            s.append("r ip rule add to ").append(sub).append(" lookup ").append(TABLE).append(" priority 9000\n");
            s.append("r ip rule add iif ").append(d).append(" lookup ").append(TABLE).append(" priority 9001\n");
            s.append("r $IPT -A VPNHS_FWD -i ").append(d).append(" -o $VPN -j ACCEPT\n");
            s.append("r $IPT -A VPNHS_FWD -i $VPN -o ").append(d).append(" -m state --state ESTABLISHED,RELATED -j ACCEPT\n");
            if (dnsOn) {
                String ip = v4dns.getHostAddress();
                s.append("r $IPT -t nat -A VPNHS_DNS -i ").append(d).append(" -p udp --dport 53 -j DNAT --to-destination ").append(ip).append(":53\n");
                s.append("r $IPT -t nat -A VPNHS_DNS -i ").append(d).append(" -p tcp --dport 53 -j DNAT --to-destination ").append(ip).append(":53\n");
            }
            if (Prefs.blockV6()) s.append("r $IP6 -A VPNHS_FWD6 -i ").append(d).append(" -j DROP\n");
        }
        s.append("echo APPLY_DONE\n");
        try {
            String out = su(s.toString(), 40);
            lastResult = out.trim();
            applied = out.contains("APPLY_DONE");
            if (applied) appliedKey = key(vpnIface, downs, dns);
            return out.contains("FAIL:") ? "applied with warnings:\n" + failLines(out) : "ok";
        } catch (Throwable t) {
            applied = false;
            lastResult = String.valueOf(t.getMessage());
            return "root failed: " + t.getMessage();
        }
    }

    private static String failLines(String out) {
        StringBuilder sb = new StringBuilder();
        for (String l : out.split("\n")) if (l.startsWith("FAIL:")) sb.append(l).append('\n');
        return sb.toString().trim();
    }

    synchronized void clear() {
        if (!applied && appliedKey.length() == 0) return;
        try { su(header() + cleanupBlock() + "echo CLEAR_DONE\n", 30); } catch (Throwable ignored) {}
        applied = false;
        appliedKey = "";
    }
}
