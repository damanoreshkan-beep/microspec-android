package apk.microspec;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * What is listening on this device itself.
 *
 * There is no listing to read: Android 10 gave /proc/net/{tcp,tcp6} the proc_net_tcp_udp SELinux type and
 * denies it to every appdomain except `shell`, so netstat, ss and a child process are all closed too. The
 * only question left is asked one connect at a time. Measured on an ARM Linux box: a refused loopback
 * connect is a median 0.48ms, so all 65535 of them cost seconds, not minutes.
 *
 * This class returns EVIDENCE and never a verdict. `packages/runtime/portid.js` decides what the bytes
 * mean, because CI runs Chromium and will never run this file — a guess made here is a guess no gate can
 * test.
 *
 * Two facts that shaped it:
 *   · 127.0.0.1 and ::1 are different destinations. An IPV6_V6ONLY listener on ::1 is invisible to the
 *     IPv4 sweep, so both are swept and the family travels with the result.
 *   · A single connect does not prove a service LIVES there. Two ports on the measured box answered one
 *     sweep and refused the next; identification uses a second connection, and a port that refuses it is
 *     reported as `gone` rather than as a service.
 */
final class LocalPorts {

    interface Sink {
        void onPort(int port, String family, String probe, String hex, String tls, String cert, String proto, boolean gone, int ms);
        void onProgress(int scanned, int total, int found);
        void onDone(int scanned, int total, int found, long elapsed, String addrs);
        void onFail(String detail);
    }

    private static final int THREADS = 32;      // 32 sockets is 0.1% of AOSP's 32768 RLIMIT_NOFILE; 256 in
                                                // the control run bought nothing and added timeouts
    private static final int CONNECT_MS = 100;  // loopback refuses in under a millisecond — this is generous
    private static final int PASSIVE_MS = 150;  // SSH/SMTP/FTP/IMAP/POP3 greet unprompted or not at all
    private static final int HTTP_MS = 500;
    private static final int TLS_MS = 750;
    private static final int MAX_BYTES = 1536;  // a status line, its headers and an early <title> fit; a
                                                // whole page would only make the frame expensive to carry

    private static volatile boolean running = false;
    private static ExecutorService pool;

    static boolean running() { return running; }

    static void stop() {
        running = false;
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
    }

    static void start(String spec, boolean ipv6, boolean identify, Sink sink) throws Exception {
        if (running) return;
        final int[] ports = parsePorts(spec);
        if (ports.length == 0) throw new Exception("unavailable");

        final List<InetAddress> addrs = new ArrayList<>();
        addrs.add(InetAddress.getByName("127.0.0.1"));
        if (ipv6) {
            try { addrs.add(InetAddress.getByName("::1")); } catch (Exception noV6) { ShellBridge.log("ports: no ::1"); }
        }

        // What was actually swept, reported rather than assumed: a device with no ::1 sweeps one family,
        // and a page that printed both would be describing a sweep that never ran.
        final StringBuilder swept = new StringBuilder();
        for (InetAddress a : addrs) swept.append(swept.length() > 0 ? "," : "").append(a.getHostAddress());

        running = true;
        pool = Executors.newFixedThreadPool(THREADS);
        final long t0 = System.currentTimeMillis();
        final int total = ports.length * addrs.size();
        final AtomicInteger scanned = new AtomicInteger(0);
        final AtomicInteger found = new AtomicInteger(0);
        ShellBridge.log("ports sweep " + total + " probes over " + addrs.size() + " address(es)");

        for (final InetAddress addr : addrs) {
            final String family = addr.getAddress().length == 16 ? "6" : "4";
            for (final int port : ports) {
                pool.execute(() -> {
                    try {
                        if (running && open(addr, port)) {
                            found.incrementAndGet();
                            long p0 = System.currentTimeMillis();
                            if (identify) probe(addr, family, port, sink, p0);
                            else sink.onPort(port, family, "", "", "", "", "", false, (int) (System.currentTimeMillis() - p0));
                        }
                    } catch (Exception ignored) {
                    } finally {
                        int n = scanned.incrementAndGet();
                        // 65k connects with nothing on screen reads as a hang, and the first open port can
                        // be tens of thousands in. Every 1024th, not every one — a frame per port would be
                        // 65535 crossings of the bridge for a list with five rows in it.
                        if (n % 1024 == 0) sink.onProgress(n, total, found.get());
                        if (n >= total) {
                            running = false;
                            sink.onDone(n, total, found.get(), System.currentTimeMillis() - t0, swept.toString());
                            ShellBridge.log("ports sweep done " + found.get() + "/" + n + " in " + (System.currentTimeMillis() - t0) + "ms");
                        }
                    }
                });
            }
        }
    }

    /** The sweep connect. Nothing is written and nothing is read — this only asks whether anyone is home. */
    private static boolean open(InetAddress addr, int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(addr, port), CONNECT_MS);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * A second connection, and up to three questions on it — in this order because the first bytes of HTTP
     * and TLS are incompatible: once a GET has been written the socket cannot be rewound into a handshake.
     *
     *   1. say nothing and listen. A protocol that greets first has now identified itself for free.
     *   2. only into silence, ask HTTP. Redis answers this one by naming the command it could not parse,
     *      which is an identification we get without ever writing Redis bytes at an unknown socket.
     *   3. if the bytes are still unintelligible (or start a TLS record), one fresh socket for a handshake.
     *
     * Nothing is written to 9100-9107: nmap excludes them by default because an arbitrary probe makes
     * printers print, and a diagnostic that produces paper is not diagnostic.
     */
    private static void probe(InetAddress addr, String family, int port, Sink sink, long t0) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(addr, port), CONNECT_MS);
        } catch (Exception refused) {
            // It took the sweep connect and refuses this one. Measured twice on the control box: that is a
            // transient socket, not a service, and calling it one would be the scan's most confident lie.
            try { s.close(); } catch (Exception ignored) { }
            sink.onPort(port, family, "", "", "", "", "", true, (int) (System.currentTimeMillis() - t0));
            return;
        }

        byte[] got = new byte[0];
        String probe = "silent";
        try {
            s.setSoTimeout(PASSIVE_MS);
            got = read(s.getInputStream());
            if (got.length > 0) probe = "passive";

            boolean quiet = got.length == 0;
            if (quiet && !(port >= 9100 && port <= 9107)) {
                OutputStream out = s.getOutputStream();
                out.write("GET / HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"));
                out.flush();
                s.setSoTimeout(HTTP_MS);
                got = read(s.getInputStream());
                if (got.length > 0) probe = "http";
            }
        } catch (Exception ignored) {
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }

        // A TLS endpoint answers a plaintext GET with an alert record (0x15) or, at some stacks, nothing at
        // all. Both are worth one handshake; anything that already spoke a text protocol is not.
        boolean tlsWorthTrying = got.length == 0 || got[0] == 0x15 || got[0] == 0x16;
        if (tlsWorthTrying) {
            String[] tls = handshake(addr, port);
            if (!tls[0].isEmpty()) {
                sink.onPort(port, family, "handshake_ok".equals(tls[0]) ? "tls" : probe, hex(got),
                        tls[0], tls[1], tls[2], false, (int) (System.currentTimeMillis() - t0));
                return;
            }
        }
        sink.onPort(port, family, probe, hex(got), "", "", "", false, (int) (System.currentTimeMillis() - t0));
    }

    /**
     * { verdict, certificate subject, protocol }. The trust manager accepts everything ON PURPOSE and only
     * on this diagnostic socket: the question is "does this speak TLS and what does it call itself", never
     * "is this trustworthy". A certificate obtained this way is a claim, and the page labels it as one.
     */
    private static String[] handshake(InetAddress addr, int port) {
        SSLSocket s = null;
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{ new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            } }, new java.security.SecureRandom());

            s = (SSLSocket) ctx.getSocketFactory().createSocket();
            s.connect(new InetSocketAddress(addr, port), CONNECT_MS);
            s.setSoTimeout(TLS_MS);
            s.startHandshake();

            String subject = "";
            try {
                java.security.cert.Certificate[] chain = s.getSession().getPeerCertificates();
                if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate) {
                    subject = ((X509Certificate) chain[0]).getSubjectX500Principal().getName();
                }
            } catch (Exception noCert) { /* handshaking without one is still TLS */ }
            return new String[]{ "handshake_ok", subject, String.valueOf(s.getSession().getProtocol()) };
        } catch (javax.net.ssl.SSLException alert) {
            // It speaks TLS and refused us — a protocol version or cipher we did not offer. Still conclusive.
            return new String[]{ "alert", "", "" };
        } catch (java.net.SocketTimeoutException t) {
            return new String[]{ "timeout", "", "" };
        } catch (Exception e) {
            return new String[]{ "", "", "" };
        } finally {
            try { if (s != null) s.close(); } catch (Exception ignored) { }
        }
    }

    /** Everything that arrives before the cap or the timeout. A short read is normal, not a failure. */
    private static byte[] read(InputStream in) {
        byte[] buf = new byte[MAX_BYTES];
        int n = 0;
        try {
            while (n < MAX_BYTES) {
                int r = in.read(buf, n, MAX_BYTES - n);
                if (r <= 0) break;
                n += r;
            }
        } catch (Exception stopHere) { /* a timeout with bytes already in hand is a complete answer */ }
        byte[] out = new byte[n];
        System.arraycopy(buf, 0, out, 0, n);
        return out;
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex(byte[] b) {
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            out[i * 2] = HEX[(b[i] >> 4) & 0xf];
            out[i * 2 + 1] = HEX[b[i] & 0xf];
        }
        return new String(out);
    }

    /** "1-65535" or "22,80,8000-8100". Out-of-range and malformed parts are dropped, never clamped silently
     *  into a different question than the one asked. */
    private static int[] parsePorts(String spec) {
        String s = (spec == null || spec.trim().isEmpty()) ? "1-65535" : spec.trim();
        java.util.LinkedHashSet<Integer> set = new java.util.LinkedHashSet<>();
        for (String part : s.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            try {
                int dash = part.indexOf('-');
                if (dash > 0) {
                    int a = Integer.parseInt(part.substring(0, dash).trim());
                    int b = Integer.parseInt(part.substring(dash + 1).trim());
                    for (int p = Math.max(1, a); p <= Math.min(65535, b); p++) set.add(p);
                } else {
                    int p = Integer.parseInt(part);
                    if (p >= 1 && p <= 65535) set.add(p);
                }
            } catch (Exception malformed) { ShellBridge.log("ports: bad range " + part); }
        }
        int[] out = new int[set.size()];
        int i = 0;
        for (int p : set) out[i++] = p;
        return out;
    }
}
