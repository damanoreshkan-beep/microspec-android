package apk.microspec;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The phone as a station other devices can open. This is the one capability that is not about reading the
 * device at all — it is about the device being reachable, which no browser can ever be.
 *
 * Deliberately small: HTTP/1.1, GET and HEAD, everything served from memory. The page puts resources in
 * (server.put) and the shell hands them out; the shell never invents content, exactly as everywhere else.
 * No routing DSL, no file system, no uploads — a listening socket is enough surface as it is.
 *
 * It runs inside the foreground service, because a bare socket in a backgrounded app is closed by the
 * system within minutes and a station that only works while you look at it is not a station.
 */
final class LanServer {

    private static ServerSocket socket;
    private static Thread thread;
    private static volatile int port = 0;
    private static volatile int hits = 0;
    private static volatile boolean loopback = false;
    private static volatile boolean once = false;
    private static volatile boolean stopBackground = false;
    private static volatile boolean mcp = false;
    private static volatile String token = null;
    private static Context app;

    /** path -> [contentType, bytes]. Bounded by whatever the page puts; nothing is read from disk. */
    private static final Map<String, Object[]> ROUTES = Collections.synchronizedMap(new HashMap<>());

    static boolean running() { return socket != null && !socket.isClosed(); }

    static JSONObject start(Context ctx, JSONObject args) throws Exception {
        boolean local = args.optBoolean("loopback", false);
        if (running()) {
            if (local && !loopback) throw new Exception("a server open to the network is running");
            return status(ctx);
        }
        int want = args.optInt("port", 8080);

        socket = local ? new ServerSocket(want, 1, InetAddress.getByAddress(new byte[]{ 127, 0, 0, 1 })) : new ServerSocket(want);
        port = socket.getLocalPort();
        hits = 0;
        loopback = local;
        once = args.optBoolean("once", false);
        mcp = args.optBoolean("mcp", false);
        if (mcp && !local) throw new Exception("mcp needs loopback");
        token = mcp ? tokenOf(ctx) : null;
        stopBackground = once && !BackgroundService.running;
        app = ctx.getApplicationContext();
        if (mcp) { Node.remember(app, "mcp", true); Node.rememberPort(app, port); }

        thread = new Thread(() -> {
            while (running()) {
                try {
                    Socket client = socket.accept();
                    Thread conn = new Thread(() -> handle(client), "ms-lan-conn");
                    conn.setDaemon(true);
                    conn.start();
                } catch (Exception e) {
                    if (running()) ShellBridge.log("lan accept failed " + e);
                }
            }
        }, "ms-lan");
        thread.setDaemon(true);
        thread.start();

        ShellBridge.log("lan listening on " + port);
        return status(ctx);
    }

    private static void handle(Socket client) {
        try {
            client.setSoTimeout(5000);
            InputStream in = client.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b, nl = 0;
            while ((b = in.read()) != -1) {                 // read the request line + headers only
                head.write(b);
                nl = (b == '\n') ? nl + 1 : (b == '\r' ? nl : 0);
                if (nl >= 2) break;
                if (head.size() > 8192) break;              // a request head this large is not ours
            }
            String headText = head.toString("UTF-8");
            String[] lines = headText.split("\r?\n");
            String[] parts = lines[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            String query = "";
            String path = rawPath;
            int q = rawPath.indexOf('?');
            if (q >= 0) { path = rawPath.substring(0, q); query = rawPath.substring(q + 1); }

            OutputStream out = client.getOutputStream();
            boolean served = false;

            if (mcp && ("/mcp".equals(path) || path.startsWith("/x/")) && !authorized(lines)) {
                write(out, 401, "text/plain", "unauthorized".getBytes("UTF-8"), false);
            } else if (mcp && "POST".equals(method) && "/mcp".equals(path)) {
                int len = contentLength(lines);
                String body = len > 0 ? readBody(in, len) : "";
                String reply = Mcp.handle(app, body);
                if (reply == null) write(out, 202, "text/plain", new byte[0], false);
                else { hits++; write(out, 200, "application/json", reply.getBytes("UTF-8"), false); }
            } else if (mcp && "GET".equals(method) && path.startsWith("/x/")) {
                // A plain-curl shortcut past the protocol: /x/<action>?a=<base64 json args>.
                try {
                    String action = path.substring(3);
                    JSONObject args = argsOf(query);
                    JSONObject value = ShellBridge.local(app, action, args);
                    hits++;
                    write(out, 200, "application/json", value.toString().getBytes("UTF-8"), false);
                } catch (Exception e) {
                    write(out, 400, "application/json", new JSONObject().put("error", String.valueOf(e.getMessage())).toString().getBytes("UTF-8"), false);
                }
            } else if (mcp && "GET".equals(method) && path.startsWith("/t/")) {
                // Trigger hook: anything that can open a URL (a browser link, an NFC tag, a routine, a
                // home-screen shortcut) fires an event here. The token rides in the query because an opener
                // cannot set an Authorization header; the /mcp poller drains the events via control.events.
                String qtok = queryParam(query, "token");
                if (token == null || qtok == null
                        || !java.security.MessageDigest.isEqual(qtok.getBytes("UTF-8"), token.getBytes("UTF-8"))) {
                    write(out, 401, "text/plain", "unauthorized".getBytes("UTF-8"), false);
                } else {
                    Events.push(java.net.URLDecoder.decode(path.substring(3), "UTF-8"));
                    hits++;
                    write(out, 200, "text/plain", "ok".getBytes("UTF-8"), false);
                }
            } else {
                Object[] res = ROUTES.get(path);
                served = res != null && "GET".equals(method);
                if (!"GET".equals(method) && !"HEAD".equals(method)) {
                    write(out, 405, "text/plain", "method not allowed".getBytes("UTF-8"), false);
                } else if (res == null) {
                    write(out, 404, "text/plain", ("not found: " + path).getBytes("UTF-8"), false);
                } else {
                    hits++;
                    write(out, 200, (String) res[0], (byte[]) res[1], "HEAD".equals(method));
                }
            }
            out.flush();
            client.close();
            if (once && served) stop();
        } catch (Exception e) {
            ShellBridge.log("lan handle failed " + e);
            try { client.close(); } catch (Exception ignored) { }
        }
    }

    static synchronized String tokenOf(Context ctx) {
        android.content.SharedPreferences prefs = ctx.getSharedPreferences("ms_lan", Context.MODE_PRIVATE);
        String saved = prefs.getString("mcp_token", null);
        if (saved != null) return saved;
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder hex = new StringBuilder();
        for (byte b : raw) hex.append(String.format("%02x", b));
        prefs.edit().putString("mcp_token", hex.toString()).apply();
        return hex.toString();
    }

    private static boolean authorized(String[] lines) {
        String want = "Bearer " + token;
        for (String l : lines) {
            int c = l.indexOf(':');
            if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase("authorization")) {
                return MessageDigest.isEqual(l.substring(c + 1).trim().getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8));
            }
        }
        return false;
    }

    private static int contentLength(String[] lines) {
        for (String l : lines) {
            int c = l.indexOf(':');
            if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase("content-length")) {
                try { return Integer.parseInt(l.substring(c + 1).trim()); } catch (Exception e) { return 0; }
            }
        }
        return 0;
    }

    private static String readBody(InputStream in, int len) throws Exception {
        if (len > 1_000_000) len = 1_000_000;              // a control call is small; this is a guard, not a stream
        byte[] buf = new byte[len];
        int off = 0, n;
        while (off < len && (n = in.read(buf, off, len - off)) != -1) off += n;
        return new String(buf, 0, off, "UTF-8");
    }

    /** `?a=<base64 json>` → the args object, or empty. The query is the only way curl passes a body on a GET. */
    private static JSONObject argsOf(String query) {
        for (String pair : query.split("&")) {
            if (pair.startsWith("a=")) {
                try {
                    byte[] raw = android.util.Base64.decode(pair.substring(2), android.util.Base64.URL_SAFE | android.util.Base64.DEFAULT);
                    return new JSONObject(new String(raw, "UTF-8"));
                } catch (Exception e) { return new JSONObject(); }
            }
        }
        return new JSONObject();
    }

    /** Read one `name=value` from a raw query string, URL-decoded, or null. */
    private static String queryParam(String query, String name) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                try { return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"); } catch (Exception e) { return null; }
            }
        }
        return null;
    }

    private static void write(OutputStream out, int code, String type, byte[] body, boolean headOnly) throws Exception {
        String head = "HTTP/1.1 " + code + "\r\n"
                + "content-type: " + type + "\r\n"
                + "content-length: " + body.length + "\r\n"
                + "cache-control: no-store\r\n"
                // Same-origin only: this is a station on your own network, not a public API, and a page
                // from anywhere being able to read it would be a surprise nobody asked for.
                + "connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        if (!headOnly) out.write(body);
    }

    static JSONObject put(JSONObject args) throws Exception {
        String path = args.getString("path");
        if (!path.startsWith("/")) path = "/" + path;
        byte[] body = android.util.Base64.decode(args.getString("base64"), android.util.Base64.DEFAULT);
        ROUTES.put(path, new Object[]{ args.optString("contentType", "application/octet-stream"), body });
        return new JSONObject().put("path", path).put("bytes", body.length);
    }

    static JSONObject stop() throws Exception {
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        socket = null;
        thread = null;
        port = 0;
        if (once) ROUTES.clear();
        if (stopBackground && app != null) Background.stop(app);
        if (mcp) Node.remember(app, "mcp", false);
        loopback = false;
        once = false;
        stopBackground = false;
        ShellBridge.log("lan stopped");
        return new JSONObject().put("running", false);
    }

    static JSONObject status(Context ctx) throws Exception {
        JSONObject o = new JSONObject().put("running", running()).put("hits", hits).put("routes", ROUTES.size());
        if (running()) {
            o.put("port", port);
            String ip = loopback ? "127.0.0.1" : address(ctx);
            if (ip != null) o.put("url", "http://" + ip + ":" + port + "/");
            if (mcp && token != null) o.put("token", token);
        }
        return o;
    }

    /** The address another device can actually reach — the wifi one, not loopback. */
    private static String address(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int ip = wm.getConnectionInfo().getIpAddress();
                if (ip != 0) return String.format("%d.%d.%d.%d", ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
            }
        } catch (Exception ignored) { }
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface n : ifs) {
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a.getHostAddress() != null && a.getHostAddress().indexOf(':') < 0) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }
}
