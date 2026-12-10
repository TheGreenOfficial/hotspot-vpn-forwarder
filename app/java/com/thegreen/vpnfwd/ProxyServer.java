package com.thegreen.vpnfwd;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One port, every protocol: HTTP proxy, HTTPS (CONNECT), SOCKS4/4a, SOCKS5
 * (TCP + UDP ASSOCIATE). The first byte of each connection decides.
 * Plain GETs to the proxy itself serve a status page, /proxy.pac and
 * Windows one-click scripts, so a PC needs zero typing.
 */
final class ProxyServer {

    // ====================================================================== client connection abstraction

    abstract static class Conn {
        InputStream in;
        OutputStream out;
        InetSocketAddress peer;
        InetSocketAddress local;
        abstract void shutOut();
        abstract void close();
    }

    static final class SockConn extends Conn {
        final Socket s;
        SockConn(Socket s) throws IOException {
            this.s = s;
            in = s.getInputStream();
            out = s.getOutputStream();
            peer = (InetSocketAddress) s.getRemoteSocketAddress();
            local = (InetSocketAddress) s.getLocalSocketAddress();
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
        }
        void shutOut() { try { s.shutdownOutput(); } catch (IOException ignored) {} }
        void close() { try { s.close(); } catch (IOException ignored) {} }
    }

    /** Raw-fd connection, used only by the device-bound ("strict") listeners. */
    static final class FdConn extends Conn {
        final FileDescriptor fd;
        final AtomicBoolean closed = new AtomicBoolean(false);
        FdConn(FileDescriptor fd, InetSocketAddress peer) {
            this.fd = fd;
            this.peer = peer;
            in = new FileInputStream(fd);
            out = new FileOutputStream(fd);
            InetSocketAddress l = null;
            try {
                SocketAddress la = Os.getsockname(fd);
                if (la instanceof InetSocketAddress) l = (InetSocketAddress) la;
                Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_KEEPALIVE, 1);
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, 1);
            } catch (Throwable ignored) {}
            local = l != null ? l : new InetSocketAddress(0);
        }
        void shutOut() { try { Os.shutdown(fd, OsConstants.SHUT_WR); } catch (Throwable ignored) {} }
        void close() {
            if (closed.compareAndSet(false, true)) {
                try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (Throwable ignored) {}
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    // ====================================================================== session tracking

    static final class ClientStat {
        final AtomicInteger conns = new AtomicInteger();
        final AtomicLong bytes = new AtomicLong();
        volatile long lastSeen;
    }

    final class Session {
        final Conn c;
        final String ip;
        volatile Net.Sel sel;
        volatile Socket remote;
        volatile DatagramSocket udpIn, udpOut;
        volatile InputStream cinOverride;   // buffered stream when HTTP sniffing read ahead
        volatile long last = System.currentTimeMillis();
        volatile long clientDoneAt = 0;     // client stopped sending (EOF); remote gets a grace period to finish
        private final AtomicBoolean closed = new AtomicBoolean(false);

        Session(Conn c) {
            this.c = c;
            this.ip = c.peer.getAddress().getHostAddress();
            sessions.add(this);
            totalConns.incrementAndGet();
            if (!clients.containsKey(ip)) AppLog.i("New device connected: " + ip);
            ClientStat st = stat(ip);
            st.conns.incrementAndGet();
            st.lastSeen = last;
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            c.close();
            Socket r = remote; if (r != null) try { r.close(); } catch (IOException ignored) {}
            DatagramSocket a = udpIn; if (a != null) a.close();
            DatagramSocket b = udpOut; if (b != null) b.close();
            sessions.remove(this);
            stat(ip).conns.decrementAndGet();
        }
    }

    static final class BlockedException extends IOException {
        BlockedException(String m) { super(m); }
    }

    // ====================================================================== state

    private static final long IDLE_MS = 15 * 60 * 1000L;
    private static final long HALF_CLOSE_MS = 30 * 1000L;
    private static final int MAX_SESSIONS = 900;

    private final Net net;
    private final Set<Session> sessions = Collections.synchronizedSet(new HashSet<Session>());
    private final ConcurrentHashMap<String, ClientStat> clients = new ConcurrentHashMap<String, ClientStat>();
    private final ExecutorService pool = Executors.newCachedThreadPool(new ThreadFactory() {
        private final AtomicInteger n = new AtomicInteger();
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "px-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    final AtomicLong bytesFromClients = new AtomicLong();
    final AtomicLong bytesToClients = new AtomicLong();
    final AtomicLong totalConns = new AtomicLong();

    private volatile boolean running;
    private volatile int port;
    volatile String bindError;

    // wildcard listener
    private volatile boolean wildWanted;
    private volatile ServerSocket wildSocket;
    private Thread wildThread;
    // device-bound listeners
    private final Map<String, FileDescriptor> strictFds = new HashMap<String, FileDescriptor>();
    private final Set<String> strictWanted = Collections.synchronizedSet(new HashSet<String>());
    private final Map<String, Thread> strictThreads = new HashMap<String, Thread>();
    volatile String strictInfo = "";
    private volatile boolean strictBroken = false;

    ProxyServer(Net net) { this.net = net; }

    ClientStat stat(String ip) {
        ClientStat s = clients.get(ip);
        if (s == null) {
            ClientStat n = new ClientStat();
            ClientStat old = clients.putIfAbsent(ip, n);
            s = old != null ? old : n;
        }
        return s;
    }

    // ====================================================================== lifecycle

    synchronized void start(int port) {
        this.port = port;
        running = true;
        pool.execute(new Runnable() {
            @Override public void run() {
                while (running) {
                    try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
                    long now = System.currentTimeMillis();
                    ArrayList<Session> snap;
                    synchronized (sessions) { snap = new ArrayList<Session>(sessions); }
                    for (Session s : snap) {
                        if (now - s.last > IDLE_MS) s.close();
                        else if (s.clientDoneAt > 0 && now - s.clientDoneAt > HALF_CLOSE_MS) s.close();
                    }
                }
            }
        });
    }

    synchronized void stop() {
        running = false;
        stopWildcard();
        stopAllStrict();
        closeAll();
        pool.shutdownNow();
    }

    boolean isListening() {
        ServerSocket w = wildSocket;
        boolean wild = wildWanted && w != null && !w.isClosed();
        synchronized (strictFds) { return wild || !strictFds.isEmpty(); }
    }

    int activeSessions() { return sessions.size(); }

    List<String[]> clientSnapshot() {
        ArrayList<String[]> out = new ArrayList<String[]>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ClientStat> e : clients.entrySet()) {
            ClientStat s = e.getValue();
            if (now - s.lastSeen < 10 * 60 * 1000L || s.conns.get() > 0) {
                out.add(new String[] { e.getKey(), String.valueOf(s.conns.get()), String.valueOf(s.bytes.get()) });
            }
        }
        return out;
    }

    void closeAll() {
        ArrayList<Session> snap;
        synchronized (sessions) { snap = new ArrayList<Session>(sessions); }
        for (Session s : snap) s.close();
    }

    /** Called when a VPN went away / was replaced: drop everything that rode on it. */
    void closeVpnSessions(android.net.Network lost) {
        ArrayList<Session> snap;
        synchronized (sessions) { snap = new ArrayList<Session>(sessions); }
        int n = 0;
        for (Session s : snap) {
            Net.Sel sel = s.sel;
            if (sel != null && sel.vpn && (lost == null || lost.equals(sel.net) || !sel.net.equals(net.vpn))) { s.close(); n++; }
        }
        if (n > 0) AppLog.i("VPN changed: closed " + n + " connection(s) so clients reconnect on the new one");
    }

    /** A VPN just appeared: connections that started "direct" must restart so they use it. */
    void closeDirectSessions() {
        ArrayList<Session> snap;
        synchronized (sessions) { snap = new ArrayList<Session>(sessions); }
        int n = 0;
        for (Session s : snap) {
            Net.Sel sel = s.sel;
            if (sel != null && !sel.vpn) { s.close(); n++; }
        }
        if (n > 0) AppLog.i("VPN is up: restarted " + n + " direct connection(s) so they go through it");
    }

    /** Make the set of listening sockets match the settings + the currently visible hotspot interfaces. */
    synchronized void syncListeners(List<String> hotspotIfaces) {
        if (!running) return;
        // While a VPN is active Android tends to pull our replies to the PC into the tunnel; pinning the
        // listener to the hotspot interface prevents that. Without a VPN the plain listener is used.
        boolean strict = !strictBroken && Prefs.strictBind()
                && Native.AVAILABLE && !hotspotIfaces.isEmpty();
        if (strict) {
            stopWildcard();
            for (String dev : hotspotIfaces) {
                if (!strictThreads.containsKey(dev) || !strictThreads.get(dev).isAlive()) startStrict(dev);
            }
            ArrayList<String> gone = new ArrayList<String>();
            for (String dev : strictThreads.keySet()) if (!hotspotIfaces.contains(dev)) gone.add(dev);
            for (String dev : gone) stopStrict(dev);
        } else {
            stopAllStrict();
            if (wildThread == null || !wildThread.isAlive()) startWildcard();
        }
    }

    // ---------------------------------------------------------------------- wildcard listener

    private void startWildcard() {
        wildWanted = true;
        wildThread = new Thread(new Runnable() {
            @Override public void run() { wildLoop(); }
        }, "listen-any");
        wildThread.setDaemon(true);
        wildThread.start();
    }

    private void stopWildcard() {
        wildWanted = false;
        ServerSocket s = wildSocket;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        wildSocket = null;
        wildThread = null;
    }

    private void wildLoop() {
        while (wildWanted && running) {
            ServerSocket s = null;
            try {
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port), 256);
                wildSocket = s;
                bindError = null;
                AppLog.i("Listening on all interfaces, port " + port);
                while (wildWanted && running) {
                    Socket c = s.accept();
                    try { dispatch(new SockConn(c)); } catch (IOException e) { try { c.close(); } catch (IOException ignored) {} }
                }
            } catch (IOException e) {
                if (!wildWanted || !running) break;
                bindError = e.getMessage();
                AppLog.i("Listener problem (" + e.getMessage() + ") - retrying");
                try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
            } finally {
                if (s != null) try { s.close(); } catch (IOException ignored) {}
                if (wildSocket == s) wildSocket = null;
            }
        }
    }

    // ---------------------------------------------------------------------- device-bound listeners

    private void startStrict(final String dev) {
        strictWanted.add(dev);
        Thread t = new Thread(new Runnable() {
            @Override public void run() { strictLoop(dev); }
        }, "listen-" + dev);
        t.setDaemon(true);
        strictThreads.put(dev, t);
        t.start();
    }

    private void stopStrict(String dev) {
        strictWanted.remove(dev);
        closeStrictFd(dev);
        strictThreads.remove(dev);
    }

    private void stopAllStrict() {
        ArrayList<String> devs = new ArrayList<String>(strictThreads.keySet());
        for (String d : devs) stopStrict(d);
        strictInfo = "";
    }

    private void closeStrictFd(String dev) {
        FileDescriptor fd;
        synchronized (strictFds) { fd = strictFds.remove(dev); }
        if (fd != null) {
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (Throwable ignored) {}
            try { Os.close(fd); } catch (Throwable ignored) {}
        }
    }

    private void strictLoop(String dev) {
        int failures = 0;
        while (strictWanted.contains(dev) && running) {
            FileDescriptor fd = null;
            try {
                fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0);
                Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1);
                ParcelFileDescriptor dup = ParcelFileDescriptor.dup(fd);
                int raw = dup.detachFd();
                int r = Native.bindToDevice(raw, dev);
                ParcelFileDescriptor.adoptFd(raw).close();
                if (r != 0) throw new IOException("SO_BINDTODEVICE refused (errno " + (-r) + ") - kernel too old or blocked");
                Os.bind(fd, InetAddress.getByAddress(new byte[4]), port);
                Os.listen(fd, 128);
                synchronized (strictFds) { strictFds.put(dev, fd); }
                strictInfo = "device-bound on " + dev;
                bindError = null;
                failures = 0;
                AppLog.i("Listening on " + dev + ":" + port + " (device-bound)");
                while (strictWanted.contains(dev) && running) {
                    FileDescriptor cfd = Os.accept(fd, null);
                    try {
                        SocketAddress pa = Os.getpeername(cfd);
                        dispatch(new FdConn(cfd, (InetSocketAddress) pa));
                    } catch (Throwable t) {
                        try { Os.close(cfd); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                if (!strictWanted.contains(dev) || !running) break;
                failures++;
                bindError = "device bind " + dev + ": " + t.getMessage();
                AppLog.i("Strict listener " + dev + " failed: " + t.getMessage());
                if (failures >= 3) {
                    AppLog.i("Strict mode not usable here - falling back to normal listener");
                    strictInfo = "strict failed: " + t.getMessage();
                    strictBroken = true;
                    strictWanted.remove(dev);
                    break;
                }
                try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
            } finally {
                if (fd != null) {
                    synchronized (strictFds) { if (strictFds.get(dev) == fd) strictFds.remove(dev); }
                    try { Os.close(fd); } catch (Throwable ignored) {}
                }
            }
        }
    }

    // ====================================================================== per-connection logic

    private void dispatch(final Conn c) {
        if (sessions.size() >= MAX_SESSIONS) { c.close(); return; }
        try {
            pool.execute(new Runnable() {
                @Override public void run() { handleClient(c); }
            });
        } catch (Throwable t) {
            c.close();
        }
    }

    private void handleClient(Conn c) {
        Session s = null;
        try {
            InetAddress peer = c.peer.getAddress();
            if (Prefs.privateOnly() && !Net.isLanClient(peer)) {
                AppLog.i("Rejected non-LAN client " + peer.getHostAddress());
                c.close();
                return;
            }
            s = new Session(c);
            int b = c.in.read();
            if (b < 0) return;
            if (b == 5) socks5(s);
            else if (b == 4) socks4(s);
            else http(s, b);
        } catch (Throwable t) {
            // client went away or sent junk - normal on a busy network
        } finally {
            if (s != null) s.close(); else c.close();
        }
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) throw new IOException("eof");
            off += n; len -= n;
        }
    }

    /** Pick a network and connect to the target. */
    private void open(Session s, String host, InetAddress lit, int port) throws IOException {
        Net.Sel sel = net.select();
        if (sel == null) throw new BlockedException("no VPN active (kill switch)");
        s.sel = sel;
        Socket r = Net.connect(sel, host, lit, port);
        s.remote = r;
        s.last = System.currentTimeMillis();
    }

    private void pump(final Session s) {
        final Socket r = s.remote;
        if (r == null) return;
        Future<?> up = null;
        try {
            final InputStream cin = s.cinOverride != null ? s.cinOverride : s.c.in;
            up = pool.submit(new Copier(cin, r.getOutputStream(), s, true));
            new Copier(r.getInputStream(), s.c.out, s, false).run();
            s.c.shutOut();
            try { up.get(20, TimeUnit.SECONDS); } catch (Exception ignored) {}
        } catch (IOException ignored) {
        } finally {
            if (up != null) up.cancel(true);
            s.close();
        }
    }

    private final class Copier implements Runnable {
        final InputStream in; final OutputStream out; final Session s; final boolean upstream;
        Copier(InputStream in, OutputStream out, Session s, boolean upstream) {
            this.in = in; this.out = out; this.s = s; this.upstream = upstream;
        }
        @Override public void run() {
            byte[] buf = new byte[16384];
            ClientStat st = stat(s.ip);
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    long now = System.currentTimeMillis();
                    s.last = now;
                    st.lastSeen = now;
                    st.bytes.addAndGet(n);
                    (upstream ? bytesFromClients : bytesToClients).addAndGet(n);
                }
            } catch (IOException ignored) {
            } finally {
                if (upstream) {
                    s.clientDoneAt = System.currentTimeMillis();
                    Socket r = s.remote;
                    if (r != null) try { r.shutdownOutput(); } catch (IOException ignored) {}
                }
            }
        }
    }

    // ---------------------------------------------------------------------- SOCKS5

    private static void socksReply(OutputStream out, int rep) throws IOException {
        out.write(new byte[] { 5, (byte) rep, 0, 1, 0, 0, 0, 0, 0, 0 });
        out.flush();
    }

    private void socks5(Session s) throws IOException {
        InputStream in = s.c.in;
        OutputStream out = s.c.out;
        int nm = in.read();
        if (nm < 0) return;
        byte[] m = new byte[nm];
        readFully(in, m, 0, nm);
        boolean noAuth = false;
        for (byte x : m) if (x == 0) noAuth = true;
        if (!noAuth) { out.write(new byte[] { 5, (byte) 0xFF }); out.flush(); return; }
        out.write(new byte[] { 5, 0 });
        out.flush();

        byte[] h = new byte[4];
        readFully(in, h, 0, 4);
        if (h[0] != 5) return;
        int cmd = h[1], atyp = h[3];
        String host = null;
        InetAddress lit = null;
        if (atyp == 1) { byte[] a = new byte[4]; readFully(in, a, 0, 4); lit = InetAddress.getByAddress(a); }
        else if (atyp == 4) { byte[] a = new byte[16]; readFully(in, a, 0, 16); lit = InetAddress.getByAddress(a); }
        else if (atyp == 3) {
            int l = in.read();
            if (l <= 0) return;
            byte[] a = new byte[l]; readFully(in, a, 0, l); host = new String(a, "UTF-8");
        } else { socksReply(out, 8); return; }
        byte[] pb = new byte[2];
        readFully(in, pb, 0, 2);
        int port = ((pb[0] & 255) << 8) | (pb[1] & 255);

        if (cmd == 1) {
            String shown = lit != null ? lit.getHostAddress() : host;
            try {
                open(s, host, lit, port);
            } catch (BlockedException e) {
                AppLog.i("BLOCKED " + shown + ":" + port + " - " + e.getMessage());
                socksReply(out, 2); return;
            } catch (UnknownHostException e) {
                socksReply(out, 4); return;
            } catch (ConnectException e) {
                socksReply(out, 5); return;
            } catch (SocketTimeoutException e) {
                socksReply(out, 6); return;
            } catch (IOException e) {
                socksReply(out, 4); return;
            }
            socksReply(out, 0);
            pump(s);
        } else if (cmd == 3 && Prefs.udp()) {
            udpAssociate(s);
        } else {
            socksReply(out, 7);
        }
    }

    // ---------------------------------------------------------------------- SOCKS4 / 4a

    private void socks4(Session s) throws IOException {
        InputStream in = s.c.in;
        OutputStream out = s.c.out;
        byte[] h = new byte[7];
        readFully(in, h, 0, 7);
        int cmd = h[0];
        int port = ((h[1] & 255) << 8) | (h[2] & 255);
        byte[] ip = { h[3], h[4], h[5], h[6] };
        readZ(in); // user id
        String host = null;
        InetAddress lit = null;
        if (ip[0] == 0 && ip[1] == 0 && ip[2] == 0 && ip[3] != 0) host = readZ(in);
        else lit = InetAddress.getByAddress(ip);
        if (cmd != 1) { out.write(new byte[] { 0, 0x5B, 0, 0, 0, 0, 0, 0 }); return; }
        try {
            open(s, host, lit, port);
        } catch (IOException e) {
            out.write(new byte[] { 0, 0x5B, 0, 0, 0, 0, 0, 0 });
            out.flush();
            return;
        }
        out.write(new byte[] { 0, 0x5A, 0, 0, 0, 0, 0, 0 });
        out.flush();
        pump(s);
    }

    private static String readZ(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) > 0 && bo.size() < 300) bo.write(b);
        return new String(bo.toByteArray(), "UTF-8");
    }

    // ---------------------------------------------------------------------- SOCKS5 UDP

    private void udpAssociate(final Session s) throws IOException {
        final Conn c = s.c;
        final Net.Sel sel = net.select();
        if (sel == null) { socksReply(c.out, 2); return; }
        s.sel = sel;
        final InetAddress bindIp = c.local.getAddress();
        final DatagramSocket in = new DatagramSocket(new InetSocketAddress(bindIp, 0));
        final DatagramSocket outS = Net.udpSocket(sel);
        s.udpIn = in;
        s.udpOut = outS;

        byte[] ip = bindIp.getAddress();
        int p = in.getLocalPort();
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        r.write(5); r.write(0); r.write(0);
        r.write(ip.length == 4 ? 1 : 4);
        r.write(ip, 0, ip.length);
        r.write(p >> 8); r.write(p & 255);
        c.out.write(r.toByteArray());
        c.out.flush();

        final InetAddress clientIp = c.peer.getAddress();
        final SocketAddress[] clientUdp = new SocketAddress[1];
        final Map<String, InetAddress> dnsCache = new HashMap<String, InetAddress>();

        // client -> internet
        pool.execute(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[65535];
                DatagramPacket pk = new DatagramPacket(buf, buf.length);
                try {
                    while (true) {
                        pk.setLength(buf.length);
                        in.receive(pk);
                        if (!pk.getAddress().equals(clientIp)) continue;
                        clientUdp[0] = pk.getSocketAddress();
                        int len = pk.getLength();
                        if (len < 10 || buf[2] != 0) continue;     // fragments not supported
                        int atyp = buf[3], off;
                        InetAddress dst;
                        if (atyp == 1) { byte[] a = { buf[4], buf[5], buf[6], buf[7] }; dst = InetAddress.getByAddress(a); off = 8; }
                        else if (atyp == 4) { byte[] a = new byte[16]; System.arraycopy(buf, 4, a, 0, 16); dst = InetAddress.getByAddress(a); off = 20; }
                        else if (atyp == 3) {
                            int l = buf[4] & 255;
                            String hn = new String(buf, 5, l, "UTF-8");
                            dst = dnsCache.get(hn);
                            if (dst == null) { dst = Net.resolve(sel, hn)[0]; dnsCache.put(hn, dst); }
                            off = 5 + l;
                        } else continue;
                        int dport = ((buf[off] & 255) << 8) | (buf[off + 1] & 255);
                        off += 2;
                        outS.send(new DatagramPacket(buf, off, len - off, dst, dport));
                        long now = System.currentTimeMillis();
                        s.last = now;
                        bytesFromClients.addAndGet(len - off);
                    }
                } catch (Throwable t) {
                    // socket closed or resolve failed: association ends with the control connection
                }
            }
        });

        // internet -> client
        pool.execute(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[65535];
                DatagramPacket pk = new DatagramPacket(buf, buf.length);
                try {
                    while (true) {
                        pk.setLength(buf.length);
                        outS.receive(pk);
                        SocketAddress ca = clientUdp[0];
                        if (ca == null) continue;
                        byte[] src = pk.getAddress().getAddress();
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        bo.write(0); bo.write(0); bo.write(0);
                        bo.write(src.length == 4 ? 1 : 4);
                        bo.write(src, 0, src.length);
                        bo.write(pk.getPort() >> 8); bo.write(pk.getPort() & 255);
                        bo.write(buf, pk.getOffset(), pk.getLength());
                        byte[] d = bo.toByteArray();
                        in.send(new DatagramPacket(d, d.length, ca));
                        s.last = System.currentTimeMillis();
                        bytesToClients.addAndGet(pk.getLength());
                    }
                } catch (Throwable t) { /* closed */ }
            }
        });

        // the association lives exactly as long as the TCP control connection
        try {
            byte[] tmp = new byte[64];
            while (c.in.read(tmp) >= 0) { s.last = System.currentTimeMillis(); }
        } catch (IOException ignored) {}
    }

    // ---------------------------------------------------------------------- HTTP

    private static final class Head {
        String method, target, version;
        List<String> headers = new ArrayList<String>();
        String header(String name) {
            for (String h : headers) {
                int i = h.indexOf(':');
                if (i > 0 && h.substring(0, i).trim().equalsIgnoreCase(name)) return h.substring(i + 1).trim();
            }
            return null;
        }
    }

    private static String readLine(InputStream in, int first) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b = first >= 0 ? first : in.read();
        while (b >= 0 && b != '\n') {
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 16384) throw new IOException("header too long");
            b = in.read();
        }
        if (b < 0 && sb.length() == 0) throw new IOException("eof");
        return sb.toString();
    }

    private void http(Session s, int first) throws IOException {
        final BufferedInputStream cin = new BufferedInputStream(s.c.in, 8192);
        s.cinOverride = cin;
        OutputStream out = s.c.out;
        String line = readLine(cin, first);
        String[] p = line.split(" ");
        if (p.length < 3) { simple(out, 400, "text/plain", "Bad request"); return; }
        Head h = new Head();
        h.method = p[0]; h.target = p[1]; h.version = p[2];
        String l;
        int guard = 0;
        while ((l = readLine(cin, -1)).length() > 0) {
            h.headers.add(l);
            if (++guard > 200) throw new IOException("too many headers");
        }

        if (h.method.equalsIgnoreCase("CONNECT")) {
            String hp = h.target;
            String host; int port = 443;
            if (hp.startsWith("[")) {
                int e = hp.indexOf(']');
                host = hp.substring(1, e);
                if (hp.length() > e + 2) port = Integer.parseInt(hp.substring(e + 2));
            } else {
                int e = hp.lastIndexOf(':');
                if (e > 0) { host = hp.substring(0, e); port = Integer.parseInt(hp.substring(e + 1)); } else host = hp;
            }
            try {
                open(s, Net.isLiteral(host) ? null : host, Net.isLiteral(host) ? InetAddress.getByName(host) : null, port);
            } catch (BlockedException e) {
                AppLog.i("BLOCKED " + host + ":" + port + " - " + e.getMessage());
                simple(out, 503, "text/plain", "VPN is not active - blocked by kill switch");
                return;
            } catch (IOException e) {
                simple(out, 502, "text/plain", "Cannot reach " + host + ": " + e.getMessage());
                return;
            }
            out.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: VpnForwarder\r\n\r\n".getBytes("ISO-8859-1"));
            out.flush();
            pump(s);
            return;
        }

        String t = h.target;
        if (t.regionMatches(true, 0, "http://", 0, 7)) {
            String rest = t.substring(7);
            int slash = rest.indexOf('/');
            String hostport = slash >= 0 ? rest.substring(0, slash) : rest;
            String path = slash >= 0 ? rest.substring(slash) : "/";
            String host = hostport; int port = 80;
            if (hostport.startsWith("[")) {
                int e = hostport.indexOf(']');
                host = hostport.substring(1, e);
                if (hostport.length() > e + 2) port = Integer.parseInt(hostport.substring(e + 2));
            } else {
                int e = hostport.lastIndexOf(':');
                if (e > 0) { host = hostport.substring(0, e); port = Integer.parseInt(hostport.substring(e + 1)); }
            }
            try {
                open(s, Net.isLiteral(host) ? null : host, Net.isLiteral(host) ? InetAddress.getByName(host) : null, port);
            } catch (BlockedException e) {
                AppLog.i("BLOCKED " + host + " - " + e.getMessage());
                simple(out, 503, "text/plain", "VPN is not active - blocked by kill switch");
                return;
            } catch (IOException e) {
                simple(out, 502, "text/plain", "Cannot reach " + host + ": " + e.getMessage());
                return;
            }
            StringBuilder req = new StringBuilder();
            req.append(h.method).append(' ').append(path).append(" HTTP/1.1\r\n");
            for (String hd : h.headers) {
                String name = hd.indexOf(':') > 0 ? hd.substring(0, hd.indexOf(':')).trim().toLowerCase() : "";
                if (name.startsWith("proxy-") || name.equals("connection") || name.equals("keep-alive")) continue;
                req.append(hd).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            s.remote.getOutputStream().write(req.toString().getBytes("ISO-8859-1"));
            pump(s);
            return;
        }

        if (t.startsWith("/")) { localPage(s, h); return; }
        simple(out, 400, "text/plain", "Unsupported request");
    }

    // ---------------------------------------------------------------------- built-in pages for the PC

    private static void simple(OutputStream out, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        String reason = code == 200 ? "OK" : code == 404 ? "Not Found" : code == 503 ? "Service Unavailable" : code == 502 ? "Bad Gateway" : "Error";
        out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").getBytes("ISO-8859-1"));
        out.write(b);
        out.flush();
    }

    private String hostPort(Conn c) {
        InetAddress a = c.local.getAddress();
        String ip = a.getHostAddress();
        if (a instanceof Inet4Address || a.isAnyLocalAddress()) { /* ok */ } else ip = "[" + ip + "]";
        return ip + ":" + port;
    }

    private void localPage(Session s, Head h) throws IOException {
        String path = h.target;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String hp = hostPort(s.c);
        OutputStream out = s.c.out;

        if (path.equals("/proxy.pac") || path.equals("/wpad.dat")) {
            String pac = "function FindProxyForURL(url, host) {\n"
                    + "  if (isPlainHostName(host) || host == \"localhost\" || shExpMatch(host, \"*.local\")) return \"DIRECT\";\n"
                    + "  if (/^(10\\.|127\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.)/.test(host)) return \"DIRECT\";\n"
                    + "  return \"PROXY " + hp + "\";\n"
                    + "}\n";
            byte[] b = pac.getBytes("UTF-8");
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\nContent-Length: " + b.length
                    + "\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").getBytes("ISO-8859-1"));
            out.write(b);
            out.flush();
        } else if (path.equals("/windows.bat") || path.equals("/windows-off.bat")) {
            boolean on = path.equals("/windows.bat");
            String key = "\"HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings\"";
            StringBuilder b = new StringBuilder();
            b.append("@echo off\r\n");
            if (on) {
                b.append("echo Setting Windows proxy to ").append(hp).append(" ...\r\n");
                b.append("reg add ").append(key).append(" /v ProxyEnable /t REG_DWORD /d 1 /f >nul\r\n");
                b.append("reg add ").append(key).append(" /v ProxyServer /t REG_SZ /d \"").append(hp).append("\" /f >nul\r\n");
                b.append("reg add ").append(key).append(" /v ProxyOverride /t REG_SZ /d \"localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.2*;172.30.*;172.31.*;192.168.*;<local>\" /f >nul\r\n");
                b.append("reg delete ").append(key).append(" /v AutoConfigURL /f >nul 2>&1\r\n");
            } else {
                b.append("echo Turning Windows proxy off ...\r\n");
                b.append("reg add ").append(key).append(" /v ProxyEnable /t REG_DWORD /d 0 /f >nul\r\n");
            }
            b.append("powershell -NoProfile -ExecutionPolicy Bypass -Command \"$s='[DllImport(\\\"wininet.dll\\\")] public static extern bool InternetSetOption(IntPtr h,int o,IntPtr b,int l);';"
                    + "$t=Add-Type -MemberDefinition $s -Name W -Namespace N -PassThru;"
                    + "$t::InternetSetOption([IntPtr]::Zero,39,[IntPtr]::Zero,0)|Out-Null;"
                    + "$t::InternetSetOption([IntPtr]::Zero,37,[IntPtr]::Zero,0)|Out-Null\" >nul 2>&1\r\n");
            b.append("echo Done. If a program still ignores it, restart that program.\r\n");
            b.append("pause\r\n");
            byte[] body = b.toString().getBytes("UTF-8");
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\""
                    + (on ? "vpn-proxy-on.bat" : "vpn-proxy-off.bat") + "\"\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
            out.write(body);
            out.flush();
        } else if (path.equals("/") || path.equals("/index.html")) {
            Net.Sel sel = net.vpn != null ? new Net.Sel(net.vpn, true, "") : null;
            String state = sel != null ? "VPN active on <b>" + esc(net.vpnIface) + "</b> - clients using this proxy exit through it."
                    : "No VPN detected right now. Policy: " + (Prefs.policy() == Prefs.POLICY_VPN_ONLY ? "<b>blocked</b> (kill switch)" : "direct");
            String html = "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><title>VPN Forwarder</title>"
                    + "<body style='font-family:system-ui,Segoe UI,sans-serif;max-width:640px;margin:2em auto;padding:0 1em;line-height:1.5'>"
                    + "<h2>VPN Forwarder is running</h2><p>" + state + "</p>"
                    + "<h3>Set up this PC (pick one)</h3><ol>"
                    + "<li><a href='/windows.bat'>Download vpn-proxy-on.bat</a> and run it (Windows). Undo with <a href='/windows-off.bat'>vpn-proxy-off.bat</a>.</li>"
                    + "<li>Windows / macOS / Linux: set an automatic proxy script URL to <code>http://" + esc(hp) + "/proxy.pac</code></li>"
                    + "<li>Manual: HTTP/HTTPS proxy or SOCKS5 = <code>" + esc(hp) + "</code></li></ol>"
                    + "<p style='color:#666'>Check: open <a href='https://api.ipify.org'>api.ipify.org</a> - it should show your VPN's IP.</p></body>";
            simple(out, 200, "text/html", html);
        } else {
            simple(out, 404, "text/plain", "Not found");
        }
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
