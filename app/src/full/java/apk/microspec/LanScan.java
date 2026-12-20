package apk.microspec;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Who else is on this network. No browser can ask this — there are no raw sockets, no ARP, and a fetch to
 * an unknown host is blocked long before it could be used as a probe.
 *
 * FIVE sources, deliberately independent, because each is blind in a different way. The first version had
 * only ports and reverse DNS, and on a real home network it found exactly one host — the router. That was
 * an honest answer and a useless one: a modern phone or laptop opens NOTHING and firewalls the rest, so a
 * probe that asks "may I connect to a service" cannot see the devices people actually care about.
 *
 *   · UDP to a closed port — the host answers ICMP port-unreachable, which Java raises as
 *     PortUnreachableException on a CONNECTED datagram socket. It proves a machine exists BY being refused,
 *     which is why it finds what nothing else does. Hosts that drop silently are still invisible.
 *   · `ping` as a process — `/system/bin/ping` owns the raw socket a normal app cannot open.
 *     `InetAddress.isReachable` was tried and dropped: it falls back to TCP port 7, which nothing runs,
 *     and is documented to ignore its own timeout.
 *   · TCP connect on a short port list — the only one that says WHAT a host is, not just that it is there.
 *   · SSDP and mDNS — two multicast questions. The address a reply comes FROM is the discovery; parsing
 *     what it advertised is a bonus, and SSDP's SERVER line is where most human names come from.
 *   · Reverse DNS — most home routers run a DNS that knows their DHCP clients. Only asked for hosts that
 *     already answered, so a dead address never costs a lookup.
 *
 * A failure in one must never empty the others, and each keeps its own tally: "ping=0 udp=0 tcp=1" and
 * "ping=9 tcp=1" are different diagnoses, where a bare host count is the same row either way.
 */
final class LanScan {

    interface Sink {
        void onHost(String ip, String name, String ports, String via);
        void onProgress(int scanned, int total);
        void onDone(int scanned, int found, String sources);
        void onFail(String detail);
    }

    // Ports chosen for how likely a device is to answer at all, not for what the service is: a phone, a
    // printer, a TV and a NAS have almost nothing in common except that one of these is usually open.
    // Ten, not twenty: every port costs the FULL timeout on the ~245 addresses where nothing lives, and
    // that arithmetic — not the port list — is what decides whether a sweep takes 15 seconds or a minute.
    private static final int[] PORTS = { 80, 443, 22, 8080, 445, 139, 5000, 8009, 9100, 62078 };
    private static final int CONNECT_MS = 200;      // a LAN RTT is single-digit ms; this is already generous
    private static final int UDP_MS = 300;
    private static final int SSDP_MS = 3000;
    private static final int THREADS = 64;

    // Per-source tallies. A sweep that found one host says nothing about WHICH probe is dead; with these,
    // "ping=0 udp=0 tcp=1" and "ping=9 tcp=1" are different diagnoses rather than the same single row.
    private static final AtomicInteger nTcp = new AtomicInteger();
    private static final AtomicInteger nUdp = new AtomicInteger();
    private static final AtomicInteger nPing = new AtomicInteger();
    private static final AtomicInteger nSsdp = new AtomicInteger();
    private static final AtomicInteger nMdns = new AtomicInteger();

    private static volatile boolean running = false;
    private static ExecutorService pool;

    static boolean running() { return running; }

    static void stop() {
        running = false;
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
    }

    static void start(Context ctx, Sink sink) throws Exception {
        if (running) return;
        int[] range = subnet(ctx);
        if (range == null) throw new Exception("unavailable");
        final int base = range[0], first = range[1], last = range[2], self = range[3];

        running = true;
        pool = Executors.newFixedThreadPool(THREADS);
        final AtomicInteger scanned = new AtomicInteger(0);
        final AtomicInteger found = new AtomicInteger(0);
        final int total = last - first + 1;
        nTcp.set(0); nUdp.set(0); nPing.set(0); nSsdp.set(0); nMdns.set(0);
        ShellBridge.log("lan sweep " + ipOf(base | first) + " .. " + ipOf(base | last));

        // Both multicast questions run BESIDE the sweep, not after it: they answer in their own time and
        // their results are the ones with names, so making them wait behind 250 connects would show the
        // worst version of the list first.
        new Thread(() -> ssdp(ctx, sink), "ms-ssdp").start();
        new Thread(() -> mdns(ctx, sink), "ms-mdns").start();

        for (int h = first; h <= last; h++) {
            final int host = h;
            if (host == self) { scanned.incrementAndGet(); continue; }
            pool.execute(() -> {
                String ip = ipOf(base | host);
                try {
                    String[] hit = probe(ip);      // {via, ports} — the source is a FACT about the host
                    if (hit != null) {
                        found.incrementAndGet();
                        sink.onHost(ip, rdns(ip), hit[1], hit[0]);
                    }
                } catch (Exception ignored) {
                } finally {
                    int n = scanned.incrementAndGet();
                    // Fifteen seconds with nothing on screen reads as broken, so the sweep reports where it
                    // is. Every 16th, not every one — a frame per address is 250 crossings of the bridge.
                    if (n % 16 == 0) sink.onProgress(n, total);
                    if (n >= total) {
                        running = false;
                        String src = "tcp=" + nTcp + " udp=" + nUdp + " ping=" + nPing
                                + " ssdp=" + nSsdp + " mdns=" + nMdns;
                        sink.onDone(total, found.get(), src);
                        ShellBridge.log("lan sweep done " + found.get() + "/" + total + " " + src);
                    }
                }
            });
        }
    }

    /**
     * Is anything at this address? Four questions, cheapest first, because most of a /24 is empty.
     *
     * Ports alone found one host on a real home network — the router — which is an honest result and a
     * useless one: a modern phone or laptop opens NOTHING and firewalls the rest. The two probes that
     * actually find them do not need a service at all:
     *
     *   · UDP to a closed port. The host replies ICMP port-unreachable, which Java surfaces as
     *     PortUnreachableException on a CONNECTED datagram socket — proof of a machine with nothing to
     *     offer. Hosts that silently drop instead are still missed; that is why this is one source of five.
     *   · `ping` as a process. `isReachable` is documented to fall back to TCP port 7 and is known to
     *     ignore its own timeout, while /system/bin/ping owns the raw socket a normal app cannot open.
     *
     * Returns null for "nothing answered"; otherwise {which probe saw it, its open ports}.
     */
    private static String[] probe(String ip) {
        if (!running) return null;

        if (udpAlive(ip)) { nUdp.incrementAndGet(); return new String[]{ "udp", portsOf(ip) }; }
        if (pingExec(ip)) { nPing.incrementAndGet(); return new String[]{ "ping", portsOf(ip) }; }

        String open = portsOf(ip);
        if (!open.isEmpty()) { nTcp.incrementAndGet(); return new String[]{ "tcp", open }; }
        return null;
    }

    /** An ICMP port-unreachable is a host announcing itself by refusing. Silence proves nothing. */
    private static boolean udpAlive(String ip) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket();
            s.setSoTimeout(UDP_MS);
            s.connect(InetAddress.getByName(ip), 33333);      // a port nothing sane listens on
            s.send(new DatagramPacket(new byte[]{ 0 }, 1));
            s.receive(new DatagramPacket(new byte[8], 8));    // a reply here would be a surprise, not a fault
            return true;
        } catch (java.net.PortUnreachableException alive) {
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) s.close();
        }
    }

    /** The ping BINARY, which holds the raw socket a normal app cannot open. Exit 0 = the host answered. */
    private static boolean pingExec(String ip) {
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", ip).redirectErrorStream(true).start();
            if (!p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Empty string = alive with nothing open; a list = these answered. Never null once we know it is up. */
    private static String portsOf(String ip) {
        StringBuilder open = new StringBuilder();
        for (int p : PORTS) {
            if (!running) break;
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, p), CONNECT_MS);
                if (open.length() > 0) open.append(",");
                open.append(p);
            } catch (Exception ignored) {
            } finally {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
        return open.toString();
    }

    /** A name if the router's DNS knows one; empty when it answers with the address it was asked about. */
    private static String rdns(String ip) {
        try {
            String n = InetAddress.getByName(ip).getCanonicalHostName();
            return (n == null || n.equals(ip)) ? "" : n;
        } catch (Exception e) { return ""; }
    }

    /**
     * One mDNS question, asked ourselves rather than through NsdManager.
     *
     * NsdManager can only discover ONE service type per call, needs a second pass to resolve each hit, and
     * is documented to fail on concurrent resolves. We do not need any of that: the address a reply comes
     * FROM already proves a host is there, whatever it was advertising. So this sends the standard
     * meta-query and records senders — the phones, laptops, TVs and printers that answer nothing on TCP.
     *
     * The QU bit (high bit of QCLASS) asks for a UNICAST reply, which is what lets a one-shot query on an
     * ephemeral port hear the answers at all; without it responders multicast to 5353 and we would have to
     * bind a port that is usually already taken.
     */
    private static void mdns(Context ctx, Sink sink) {
        WifiManager.MulticastLock lock = null;
        DatagramSocket sock = null;
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { lock = wm.createMulticastLock("ms-mdns"); lock.setReferenceCounted(true); lock.acquire(); }

            java.io.ByteArrayOutputStream q = new java.io.ByteArrayOutputStream();
            q.write(new byte[]{ 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 });          // id, flags, 1 question
            for (String label : new String[]{ "_services", "_dns-sd", "_udp", "local" }) {
                byte[] b = label.getBytes("UTF-8");
                q.write(b.length);
                q.write(b);
            }
            q.write(0);
            q.write(new byte[]{ 0, 12 });                                        // QTYPE = PTR
            q.write(new byte[]{ (byte) 0x80, 1 });                               // QCLASS = IN, unicast reply

            byte[] out = q.toByteArray();
            sock = new DatagramSocket();
            sock.setSoTimeout(600);
            sock.send(new DatagramPacket(out, out.length, InetAddress.getByName("224.0.0.251"), 5353));

            long until = System.currentTimeMillis() + SSDP_MS;
            byte[] buf = new byte[4096];
            while (running && System.currentTimeMillis() < until) {
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try { sock.receive(in); } catch (Exception timeout) { continue; }
                nMdns.incrementAndGet();
                sink.onHost(in.getAddress().getHostAddress(), "", "", "mdns");
            }
            ShellBridge.log("lan mdns replies=" + nMdns.get());
        } catch (Exception e) {
            ShellBridge.log("lan mdns failed " + e);
        } finally {
            try { if (sock != null) sock.close(); } catch (Exception ignored) { }
            try { if (lock != null && lock.isHeld()) lock.release(); } catch (Exception ignored) { }
        }
    }

    /** One multicast question. Routers, TVs, speakers and printers answer with a SERVER line. */
    private static void ssdp(Context ctx, Sink sink) {
        WifiManager.MulticastLock lock = null;
        DatagramSocket sock = null;
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { lock = wm.createMulticastLock("ms-ssdp"); lock.setReferenceCounted(true); lock.acquire(); }
            String msg = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: 239.255.255.250:1900\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 2\r\n"
                    + "ST: ssdp:all\r\n\r\n";
            byte[] out = msg.getBytes("UTF-8");
            sock = new DatagramSocket();
            sock.setSoTimeout(600);
            sock.send(new DatagramPacket(out, out.length, InetAddress.getByName("239.255.255.250"), 1900));

            long until = System.currentTimeMillis() + SSDP_MS;
            byte[] buf = new byte[2048];
            while (running && System.currentTimeMillis() < until) {
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try { sock.receive(in); } catch (Exception timeout) { continue; }
                String ip = in.getAddress().getHostAddress();
                String body = new String(in.getData(), 0, in.getLength(), "UTF-8");
                nSsdp.incrementAndGet();
                sink.onHost(ip, header(body, "server"), "", "ssdp");
            }
            ShellBridge.log("lan ssdp replies=" + nSsdp.get());
        } catch (Exception e) {
            ShellBridge.log("lan ssdp failed " + e);
        } finally {
            try { if (sock != null) sock.close(); } catch (Exception ignored) { }
            try { if (lock != null && lock.isHeld()) lock.release(); } catch (Exception ignored) { }
        }
    }

    private static String header(String body, String name) {
        for (String line : body.split("\r?\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase(name)) return line.substring(c + 1).trim();
        }
        return "";
    }

    /**
     * {network base, first host, last host, our own host} from the interface's own prefix length.
     * Capped at a /24: a /16 is 65k connects, which is not a scan a phone should ever start.
     */
    private static int[] subnet(Context ctx) {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface n : ifs) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InterfaceAddress ia : n.getInterfaceAddresses()) {
                    java.net.InetAddress a = ia.getAddress();
                    if (a == null || a.getHostAddress() == null || a.getHostAddress().indexOf(':') >= 0) continue;
                    byte[] raw = a.getAddress();
                    int ip = ((raw[0] & 0xff) << 24) | ((raw[1] & 0xff) << 16) | ((raw[2] & 0xff) << 8) | (raw[3] & 0xff);
                    int prefix = Math.max(24, ia.getNetworkPrefixLength());   // never wider than a /24
                    int mask = prefix >= 32 ? -1 : ~((1 << (32 - prefix)) - 1);
                    int base = ip & mask;
                    int size = prefix >= 32 ? 1 : (1 << (32 - prefix));
                    return new int[]{ base, 1, Math.max(1, size - 2), ip & ~mask };
                }
            }
        } catch (Exception e) { ShellBridge.log("lan subnet failed " + e); }
        return null;
    }

    private static String ipOf(int v) {
        return ((v >> 24) & 0xff) + "." + ((v >> 16) & 0xff) + "." + ((v >> 8) & 0xff) + "." + (v & 0xff);
    }
}
