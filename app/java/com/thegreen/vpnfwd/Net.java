package com.thegreen.vpnfwd;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Everything about "which network should this connection use".
 *
 * The key idea (the fix for "works once, then dies when the VPN comes up"):
 * we never rely on Android's default routing for outbound proxy traffic.
 * For every single connection we look up the *current* VPN Network object and
 * bind the socket (and the DNS lookup!) to it explicitly. Switching VPNs just
 * means the next connection picks the new Network.
 */
final class Net {

    /** A routing decision for one connection. net == null means "unbound / OS default". */
    static final class Sel {
        final Network net;
        final boolean vpn;
        final String label;
        Sel(Network net, boolean vpn, String label) { this.net = net; this.vpn = vpn; this.label = label; }
    }

    /** One IPv4 address on one local interface. */
    static final class IfaceAddr {
        String name;
        Inet4Address ip;
        int prefix;
        String kind;          // VPN, CELL, TETHER, WIFI, ETH, OTHER
        boolean likelyHotspot;
        String subnet() {
            byte[] b = ip.getAddress();
            int a = ((b[0] & 255) << 24) | ((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255);
            int mask = prefix == 0 ? 0 : (-1 << (32 - prefix));
            int n = a & mask;
            return ((n >>> 24) & 255) + "." + ((n >>> 16) & 255) + "." + ((n >>> 8) & 255) + "." + (n & 255) + "/" + prefix;
        }
    }

    interface Listener {
        /** @param lostVpn the VPN network that just disappeared/changed, or null */
        void onNetworkEvent(Network lostVpn);
    }

    private static final Pattern RE_VPN = Pattern.compile("^(tun|tap|wg|ppp|ipsec|utun|tailscale|zt|nordlynx|proton).*");
    private static final Pattern RE_CELL = Pattern.compile("^(rmnet|ccmni|wwan|pdp|v4-|clat|rev_rmnet|seth|dummy|lo|ifb|sit|ip6|v6-|bond).*");
    private static final Pattern RE_TETHER = Pattern.compile("^(ap\\d|swlan|softap|rndis|ncm|usb|bt-pan|wigig|eth_tether|p2p|wlan[1-9]).*");
    private static final Pattern RE_V4LIT = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private final Context ctx;
    private final ConnectivityManager cm;
    private final Handler h = new Handler(Looper.getMainLooper());
    private ConnectivityManager.NetworkCallback cb;
    private Listener listener;

    volatile Network vpn;
    volatile Network upstream;
    volatile String vpnIface = "";
    volatile List<InetAddress> vpnDns = Collections.emptyList();
    volatile String upstreamDesc = "none";
    volatile boolean wifiClient;
    volatile long vpnSeenAt = 0;
    volatile boolean everVpn = false;
    /** true when Android's own default network is a VPN (so unbound sockets already ride it) */
    static volatile boolean ACTIVE_IS_VPN = false;

    Net(Context c) {
        ctx = c.getApplicationContext();
        cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    // ------------------------------------------------------------------ lifecycle

    void start(Listener l) {
        listener = l;
        refresh();
        cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { poke(null); }
            @Override public void onLost(Network n) { poke(n); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { poke(null); }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { poke(null); }
        };
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(req, cb, h);
        } catch (Throwable t) {
            AppLog.i("registerNetworkCallback failed: " + t);
            cb = null;
        }
    }

    void stop() {
        if (cb != null) {
            try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) {}
            cb = null;
        }
        listener = null;
    }

    private void poke(final Network lost) {
        Network oldVpn = vpn;
        refresh();
        Network lostVpn = null;
        if (lost != null && lost.equals(oldVpn)) lostVpn = lost;
        else if (oldVpn != null && !oldVpn.equals(vpn)) lostVpn = oldVpn;
        Listener l = listener;
        if (l != null) l.onNetworkEvent(lostVpn);
    }

    // ------------------------------------------------------------------ discovery

    /** Re-scan all networks. Cheap; also called by the UI once a second. */
    synchronized void refresh() {
        Network bestVpn = null; int vpnScore = -1; String vIface = ""; List<InetAddress> vDns = Collections.emptyList();
        Network bestUp = null; int upScore = -1; String upDesc = "none";
        boolean wifi = false;
        try {
            Network[] all = cm.getAllNetworks();
            if (all != null) for (Network n : all) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) continue;
                if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                LinkProperties lp = cm.getLinkProperties(n);
                String ifn = lp != null && lp.getInterfaceName() != null ? lp.getInterfaceName() : "?";
                boolean validated = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    int s = validated ? 2 : 1;
                    if (s > vpnScore) {
                        vpnScore = s; bestVpn = n; vIface = ifn;
                        vDns = lp != null ? new ArrayList<InetAddress>(lp.getDnsServers()) : Collections.<InetAddress>emptyList();
                    }
                } else {
                    int s = validated ? 10 : 1;
                    String t = "other";
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { s += 3; t = "Wi-Fi"; wifi = true; }
                    else if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) { s += 4; t = "Ethernet"; }
                    else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) { s += 1; t = "Mobile data"; }
                    if (s > upScore) { upScore = s; bestUp = n; upDesc = t + " (" + ifn + ")"; }
                }
            }
        } catch (Throwable t) {
            AppLog.i("refresh error: " + t);
        }
        vpn = bestVpn;
        vpnIface = vIface;
        vpnDns = vDns;
        upstream = bestUp;
        upstreamDesc = upDesc;
        wifiClient = wifi;
        try {
            Network act = cm.getActiveNetwork();
            NetworkCapabilities ac = act != null ? cm.getNetworkCapabilities(act) : null;
            ACTIVE_IS_VPN = ac != null && ac.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Throwable ignored) {}
        if (bestVpn != null) { vpnSeenAt = System.currentTimeMillis(); everVpn = true; }
    }

    // ------------------------------------------------------------------ selection

    /**
     * Pick the network for a new connection according to the policy.
     * Returns null when the connection must be refused (kill switch).
     * May block up to the grace period while the VPN is being swapped.
     */
    Sel select() {
        int policy = Prefs.policy();
        if (policy == Prefs.POLICY_DIRECT) return direct();

        Network v = vpn;
        if (v != null) return new Sel(v, true, "VPN " + vpnIface);

        // VPN is not there (yet / any more). Give a swapping VPN a moment to reappear.
        long graceMs = Prefs.graceSec() * 1000L;
        boolean waitForIt = (policy == Prefs.POLICY_VPN_ONLY)
                || (everVpn && System.currentTimeMillis() - vpnSeenAt < graceMs);
        if (waitForIt && graceMs > 0) {
            long deadline = (policy == Prefs.POLICY_VPN_ONLY)
                    ? System.currentTimeMillis() + graceMs
                    : vpnSeenAt + graceMs;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
                v = vpn;
                if (v != null) return new Sel(v, true, "VPN " + vpnIface);
            }
        }
        if (policy == Prefs.POLICY_VPN_ONLY) return null;
        return direct();
    }

    private Sel direct() {
        Network u = upstream;
        return new Sel(u, false, u != null ? "direct " + upstreamDesc : "direct (default)");
    }

    // ------------------------------------------------------------------ sockets

    static boolean isLiteral(String host) {
        return host.indexOf(':') >= 0 || RE_V4LIT.matcher(host).matches();
    }

    /** Resolve on the selected network (so DNS goes through the VPN too). */
    static InetAddress[] resolve(Sel sel, String host) throws UnknownHostException {
        if (isLiteral(host)) return new InetAddress[] { InetAddress.getByName(host) };
        InetAddress[] a = (sel != null && sel.net != null) ? sel.net.getAllByName(host) : InetAddress.getAllByName(host);
        // IPv4 first: many VPNs have no IPv6 route and v6-first just wastes time
        ArrayList<InetAddress> v4 = new ArrayList<InetAddress>(), v6 = new ArrayList<InetAddress>();
        for (InetAddress x : a) { if (x instanceof Inet4Address) v4.add(x); else v6.add(x); }
        v4.addAll(v6);
        return v4.toArray(new InetAddress[v4.size()]);
    }

    /** Open a TCP connection bound to the selected network. */
    static Socket connect(Sel sel, String host, InetAddress literal, int port) throws IOException {
        InetAddress[] addrs = literal != null ? new InetAddress[] { literal } : resolve(sel, host);
        IOException last = null;
        long budgetEnd = System.currentTimeMillis() + 15000;
        for (InetAddress a : addrs) {
            if (System.currentTimeMillis() > budgetEnd) break;
            Socket s = new Socket();
            try {
                bindOrFallback(sel, s);
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                s.connect(new InetSocketAddress(a, port), 8000);
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (IOException ignored) {}
            }
        }
        throw last != null ? last : new UnknownHostException(host);
    }


    private static volatile boolean warnedBind = false;

    /**
     * Bind to the chosen Network. If Android refuses (some VPN apps / ROMs do) but the system default
     * network already IS the VPN, plain unbound sockets are routed through it anyway - exactly like the
     * phone's own browser - so carry on unbound instead of failing every connection.
     */
    private static void bindOrFallback(Sel sel, Socket s) throws IOException {
        if (sel == null || sel.net == null) return;
        try {
            sel.net.bindSocket(s);
        } catch (IOException e) {
            if (sel.vpn && ACTIVE_IS_VPN) {
                if (!warnedBind) { warnedBind = true; AppLog.i("bind to VPN refused (" + e.getMessage() + ") - using default routing, which is the VPN"); }
            } else throw e;
        }
    }

    private static void bindOrFallback(Sel sel, DatagramSocket s) throws IOException {
        if (sel == null || sel.net == null) return;
        try {
            sel.net.bindSocket(s);
        } catch (IOException e) {
            if (!(sel.vpn && ACTIVE_IS_VPN)) throw e;
        }
    }

    static DatagramSocket udpSocket(Sel sel) throws IOException {
        DatagramSocket ds = new DatagramSocket();
        bindOrFallback(sel, ds);
        return ds;
    }

    // ------------------------------------------------------------------ diagnostics

    /** Fetch our public IP through a given network (null = OS default). */
    static String publicIp(Network n) {
        String[] urls = { "https://api.ipify.org", "https://icanhazip.com", "https://ifconfig.me/ip" };
        for (String u : urls) {
            try {
                URL url = new URL(u);
                URLConnection c = n != null ? n.openConnection(url) : url.openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                byte[] buf = new byte[80];
                int len = c.getInputStream().read(buf);
                if (len > 0) {
                    String s = new String(buf, 0, len, "UTF-8").trim();
                    if (s.length() > 0 && s.length() < 50) return s;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }


    /**
     * Does the active VPN swallow traffic for the hotspot's own subnet? If so the phone's replies to the PC
     * are pushed into the tunnel and the PC loses the proxy the moment the VPN starts. The cure lives in the
     * VPN app ("Allow LAN" / "Bypass LAN" / exclude local network), so we detect it and tell the user.
     */
    boolean vpnCapturesLan() {
        Network v = vpn;
        if (v == null) return false;
        InetAddress probe = null;
        for (IfaceAddr a : addrs()) if (a.likelyHotspot) { probe = a.ip; break; }
        if (probe == null) return false;
        try {
            LinkProperties lp = cm.getLinkProperties(v);
            if (lp == null) return false;
            RouteInfo best = null; int bestLen = -1;
            for (RouteInfo r : lp.getRoutes()) {
                if (!r.matches(probe)) continue;
                int len = r.getDestination().getPrefixLength();
                if (len > bestLen) { bestLen = len; best = r; }
            }
            if (best == null) return false;
            if (Build.VERSION.SDK_INT >= 30 && best.getType() != 1) return false;   // throw/unreachable = excluded
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ local interfaces

    /** All IPv4 addresses on this phone, classified (VPN / mobile / hotspot / ...). */
    List<IfaceAddr> addrs() {
        ArrayList<IfaceAddr> out = new ArrayList<IfaceAddr>();
        try {
            Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
            while (e != null && e.hasMoreElements()) {
                NetworkInterface ni = e.nextElement();
                try { if (!ni.isUp() || ni.isLoopback()) continue; } catch (Throwable t) { continue; }
                String name = ni.getName();
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    IfaceAddr x = new IfaceAddr();
                    x.name = name;
                    x.ip = (Inet4Address) ia.getAddress();
                    x.prefix = ia.getNetworkPrefixLength();
                    if (x.ip.isLinkLocalAddress()) continue;
                    if (RE_VPN.matcher(name).matches()) x.kind = "VPN";
                    else if (RE_CELL.matcher(name).matches()) x.kind = "CELL";
                    else if (RE_TETHER.matcher(name).matches()) x.kind = "TETHER";
                    else if (name.startsWith("wlan")) x.kind = "WIFI";
                    else if (name.startsWith("eth")) x.kind = "ETH";
                    else x.kind = "OTHER";
                    // wlan0 holds the hotspot when the phone itself is not joined to a Wi-Fi
                    boolean hot = x.kind.equals("TETHER")
                            || (x.kind.equals("WIFI") && !wifiClient)
                            || (x.kind.equals("ETH") && !wifiClient && x.ip.isSiteLocalAddress() && lastOctet(x.ip) == 1);
                    x.likelyHotspot = hot && x.ip.isSiteLocalAddress();
                    out.add(x);
                }
            }
        } catch (Throwable t) {
            AppLog.i("interface scan failed: " + t);
        }
        return out;
    }

    private static int lastOctet(Inet4Address a) { return a.getAddress()[3] & 255; }

    /** Names of the interfaces that look like the hotspot. */
    List<String> hotspotIfaces() {
        ArrayList<String> r = new ArrayList<String>();
        for (IfaceAddr a : addrs()) if (a.likelyHotspot && !r.contains(a.name)) r.add(a.name);
        return r;
    }

    // ------------------------------------------------------------------ client filtering

    /** Only LAN-looking clients may use the proxy (it must never become an open proxy). */
    static boolean isLanClient(InetAddress a) {
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 255) == 100 && (b[1] & 0xC0) == 64;   // CGNAT 100.64/10
        return (b[0] & 0xFE) == 0xFC;                                            // IPv6 ULA fc00::/7
    }
}
