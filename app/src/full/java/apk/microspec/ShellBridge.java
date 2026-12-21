package apk.microspec;

import android.app.Activity;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * full: the origin-locked bridge. ONE JavascriptInterface, so there is exactly one thing to audit.
 *
 * Three gates, all read from assets/bridge.json (written per app by the pure-Deno builder):
 *   1. origin allowlist — re-checked on EVERY navigation, never once at startup, because the page can
 *      navigate itself anywhere after load;
 *   2. https only — no bridge over cleartext, ever;
 *   3. an explicit capability list — the page gets what the file names, even where the shell implements
 *      more. The manifest is maximal by decision, so these runtime gates carry all of the safety.
 *
 * The wire is deliberately dull: call(id, action, argsJson) in, a CustomEvent('msShell:reply') out,
 * correlated by id. Nothing blocks the WebView thread; nothing is exposed but this.
 */
final class ShellBridge {

    // TAKEN from the generated catalogue, never written here. This was a hand-kept copy and it drifted the
    // first time it mattered: the catalogue said 26, this said 25, and version() reports THIS — so a
    // freshly built APK told every page it was a bridge behind, and the capability it had just gained was
    // refused as staleBridge. Reinstalling could never have fixed it. apk/java-gen.mjs --check now fails
    // on a literal here.
    static final int BRIDGE_VERSION = Catalogue.BRIDGE_VERSION;

    /**
     * A ring of the last lines the bridge wrote about itself. Every problem today cost a round trip
     * because the shell could report a RESULT but never what it did on the way there — one bit per
     * reinstall. The page reads this back through system.logs.
     */
    private static final java.util.ArrayDeque<String> LOG = new java.util.ArrayDeque<>();
    private static final int LOG_MAX = 120;

    static void log(String line) {
        synchronized (LOG) {
            if (LOG.size() >= LOG_MAX) LOG.removeFirst();
            LOG.addLast((android.os.SystemClock.elapsedRealtime() / 100) / 10.0 + "s " + line);
        }
        // mirrored to logcat under one tag, so the APK eye (vps/apk-see.sh) reads the bridge's own account of a
        // run without a device in hand; the ring stays the page's channel (system.logs)
        android.util.Log.d("msShell", line);
    }

    static JSONArray logs() {
        JSONArray out = new JSONArray();
        synchronized (LOG) { for (String l : LOG) out.put(l); }
        return out;
    }

    private static Activity activity;
    private static WebView web;
    private static String allowedOrigin = "";
    private static String capabilities = "";
    private static boolean live = false;          // is the CURRENT page allowed to see the bridge?
    private static volatile Object usbPage;

    static void install(Activity a, WebView w, String origin, String caps) {
        usbPage = null;
        Usb.pageEnded();
        live = false;
        activity = a;
        web = w;
        allowedOrigin = origin == null ? "" : origin.trim();
        capabilities = caps == null ? "" : caps;
        w.addJavascriptInterface(new Api(), "__msShell");
        Node.restore(a);
    }

    /** Every ACTION_SEND MainActivity sees, routed here because MainActivity is shared with lite and cannot
     *  reference Share. A no-op in the lite flavour (its ShellBridge does nothing). */
    static void onShareIntent(android.content.Context ctx, android.content.Intent intent) {
        try { Share.onIntent(ctx, intent); } catch (Exception ignored) { }
    }

    /** Re-evaluated on every navigation: a page that walks off our origin loses the bridge. */
    static void onPageStarted(WebView view, String url) {
        if (view != web) return;
        usbPage = null;
        Usb.pageEnded();
        live = originOf(url) != null && originOf(url).equals(allowedOrigin) && url.startsWith("https://");
        if (live) usbPage = new Object();
        // A transmitter outlives its page unless something stops it: startAdvertising belongs to the
        // PROCESS, not the document, so a reload or a walk off-origin would otherwise leave the radio
        // talking with nothing on screen that knows it. A scan is stopped when its subscription is
        // dropped; a call has no such moment, so this is it.
        if (activity != null) { try { Peripherals.silence(activity); } catch (Exception ignored) { } }
    }

    static void onDestroy(WebView view) {
        if (view == null || view != web) return;
        usbPage = null;
        Usb.pageEnded();
        live = false;
        web = null;
        activity = null;
    }

    private static String originOf(String url) {
        if (url == null) return null;
        int scheme = url.indexOf("://");
        if (scheme < 0) return null;
        int path = url.indexOf('/', scheme + 3);
        return path < 0 ? url : url.substring(0, path);
    }

    private static boolean allowed(String action) {
        if (!live) return false;
        // The capability comes from the CATALOGUE, never from the id prefix: "bg.start" belongs to
        // "background", so splitting on the dot refused every background call while the config granted it.
        String cap = Catalogue.capabilityOf(action);
        if (cap.isEmpty()) return false;
        for (String c : capabilities.split(",")) if (c.trim().equals(cap)) return true;
        return false;
    }

    // ---- the wire ----------------------------------------------------------

    static class Api {
        private final WebView source = web;

        @JavascriptInterface
        public int version() { return BRIDGE_VERSION; }

        @JavascriptInterface
        public void call(final String id, final String action, final String argsJson) {
            final Object page = usbPage;
            final Activity host = activity;
            if (host == null || action == null) return;
            host.runOnUiThread(() -> {
                if (action.startsWith("usb.") && (source != web || page != usbPage)) return;
                withPermissions(id, action, () -> dispatch(id, action, argsJson));
            });
        }

        @JavascriptInterface
        public void subscribe(final String id, final String action, final String argsJson) {
            if (activity == null) return;
            // ACK before any logic runs. A stream that neither emits nor fails leaves two very different
            // faults looking identical — the call never arrived, or it arrived and something swallowed
            // it — and nothing else in the wire can tell them apart.
            log("subscribe id=" + id + " action=" + action);
            streams.put(id, action);
            stream(id, ackFrame());
            activity.runOnUiThread(() -> withPermissions(id, action, () -> startStream(id, action, argsJson)));
        }

        @JavascriptInterface
        public void cancel(String id) {
            streams.remove(id);
            // Each source is stopped when ITS last listener leaves, not when the set happens to empty:
            // cancelling a LAN sweep used to leave a BLE scan running whenever both were open.
            if (!anyone("location.watch")) BackgroundService.sink = null;
            if (!anyone("media.command")) MediaService.sink = null;
            if (!anyone("ble.scan") && activity != null) Peripherals.stopScan(activity);
            if (!anyone("lan.scan")) LanScan.stop();
            if (!anyone("lan.ports")) LocalPorts.stop();
            if (!anyone("godot.state")) GodotLayer.sink = null;
            if (!anyone("mesh.peers")) MeshLayer.peers = null;
            if (!anyone("mesh.messages")) MeshLayer.messages = null;
            if (!anyone("mesh.receipts")) MeshLayer.receipts = null;
            if (!anyone("share.incoming")) Share.sink = null;
            if (!anyone("rf.frames")) Ax56.stopFrames();
        }
    }

    // ---- streams -----------------------------------------------------------
    // A subscribe never settles: it emits until cancelled. The page correlates by id exactly as it does
    // for a call, so the wire stays one shape — the only difference is `stream: true` on the reply.
    //
    // id -> ACTION, not a bare set. With one set every source broadcast to every subscriber, which was
    // harmless while only one stream existed at a time and becomes a real fault the moment a screen
    // subscribes to two: the radar watches BLE and the LAN together, and hosts would have arrived in the
    // device list keyed by an address they do not have.
    private static final java.util.Map<String, String> streams = java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    /** Emit to the subscribers of ONE action, and nobody else. */
    private static void emit(String action, JSONObject value) {
        for (java.util.Map.Entry<String, String> e : streams.entrySet().toArray(new java.util.Map.Entry[0])) {
            if (action.equals(e.getValue())) {
                try { stream(e.getKey(), value); } catch (Exception ignored) { }
            }
        }
    }

    /** Fail the subscribers of ONE action — a stream that dies must say so to its own callers only. */
    private static void emitFail(String action, String code, String detail) {
        for (java.util.Map.Entry<String, String> e : streams.entrySet().toArray(new java.util.Map.Entry[0])) {
            if (action.equals(e.getValue())) reply(e.getKey(), false, null, code, detail);
        }
    }

    private static boolean anyone(String action) { return streams.containsValue(action); }

    private static final java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.Map<String, Integer> perId = new java.util.concurrent.ConcurrentHashMap<>();

    private static JSONObject ackFrame() {
        try { return new JSONObject().put("ack", true); } catch (Exception e) { return new JSONObject(); }
    }

    private static void startStream(String id, String action, String argsJson) {
        log("startStream " + action + " live=" + live + " caps=" + capabilities);
        if (!allowed(action)) { log("startStream REFUSED " + action); reply(id, false, null, "unsupported", "capability not granted to this page"); return; }
        if ("flash.progress".equals(action)) {
            // The `flash` flavour pushes a line and/or a percentage here while flash.run is writing.
            FlashLayer.progress = (frame) -> { try { emit("flash.progress", frame); } catch (Exception ignored) { } };
            return;
        }
        if ("ble.scan".equals(action)) {
            try {
                Peripherals.startScan(activity, new Peripherals.Sink() {
                    @Override public void onDevice(JSONObject frame) {
                        try { emit("ble.scan", frame); } catch (Exception ignored) { }
                    }
                    @Override public void onStarted() {
                        log("scan started");
                        try { emit("ble.scan", new JSONObject().put("started", true)); } catch (Exception ignored) { }
                    }
                    @Override public void onFail(int code) {
                        log("scan failed code=" + code);
                        // A scan that produced nothing and a scan the OS refused are the same empty circle;
                        // the code is the only thing that tells them apart.
                        emitFail("ble.scan", "failed", "scanFailed:" + code);
                    }
                });
            } catch (Exception e) {
                log("startScan threw " + e);
                streams.remove(id);
                String m = String.valueOf(e.getMessage());
                String code = m.startsWith("denied") ? "denied" : m.startsWith("unavailable") ? "unavailable" : "failed";
                reply(id, false, null, code, m);   // the detail names WHICH permission or call refused
            }
            return;
        }
        if ("lan.scan".equals(action)) {
            try {
                LanScan.start(activity, new LanScan.Sink() {
                    @Override public void onHost(String ip, String name, String ports, String via) {
                        try {
                            JSONObject v = new JSONObject().put("ip", ip).put("via", via).put("at", System.currentTimeMillis());
                            if (name != null && !name.isEmpty()) v.put("name", name);
                            if (ports != null && !ports.isEmpty()) v.put("ports", ports);
                            emit("lan.scan", v);
                        } catch (Exception ignored) { }
                    }
                    // A sweep FINISHES, unlike a radio scan — and the page must be able to say "254 looked
                    // at, 6 answered" rather than leaving a spinner up over a list that stopped growing.
                    @Override public void onProgress(int scanned, int total) {
                        try { emit("lan.scan", new JSONObject().put("progress", true).put("scanned", scanned).put("total", total)); }
                        catch (Exception ignored) { }
                    }
                    @Override public void onDone(int scanned, int found, String sources) {
                        try {
                            emit("lan.scan", new JSONObject().put("done", true).put("scanned", scanned)
                                    .put("found", found).put("sources", sources));
                        } catch (Exception ignored) { }
                    }
                    @Override public void onFail(String detail) { emitFail("lan.scan", "failed", detail); }
                });
                emit("lan.scan", new JSONObject().put("started", true));
            } catch (Exception e) {
                log("lan.scan threw " + e);
                streams.remove(id);
                String m = String.valueOf(e.getMessage());
                reply(id, false, null, "unavailable".equals(m) ? "unavailable" : "failed", m);
            }
            return;
        }
        if ("lan.ports".equals(action)) {
            try {
                JSONObject a = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
                LocalPorts.start(a.optString("ports", ""), a.optBoolean("ipv6", true), a.optBoolean("identify", true),
                    new LocalPorts.Sink() {
                        @Override public void onPort(int port, String family, String probe, String hex,
                                                    String tls, String cert, String proto, boolean gone, int ms) {
                            try {
                                JSONObject v = new JSONObject().put("port", port).put("family", family)
                                        .put("ms", ms).put("at", System.currentTimeMillis());
                                // Only what was actually observed travels. An empty string for a probe that
                                // never ran would read on screen as a probe that ran and found nothing.
                                if (!probe.isEmpty()) v.put("probe", probe);
                                if (!hex.isEmpty()) v.put("hex", hex);
                                if (!tls.isEmpty()) v.put("tls", tls);
                                if (!cert.isEmpty()) v.put("cert", cert);
                                if (!proto.isEmpty()) v.put("proto", proto);
                                if (gone) v.put("gone", true);
                                emit("lan.ports", v);
                            } catch (Exception ignored) { }
                        }
                        @Override public void onProgress(int scanned, int total, int found) {
                            try { emit("lan.ports", new JSONObject().put("progress", true).put("scanned", scanned)
                                    .put("total", total).put("found", found)); } catch (Exception ignored) { }
                        }
                        @Override public void onDone(int scanned, int total, int found, long elapsed, String addrs) {
                            try { emit("lan.ports", new JSONObject().put("done", true).put("scanned", scanned)
                                    .put("total", total).put("found", found).put("elapsed", elapsed)
                                    .put("addrs", addrs)); } catch (Exception ignored) { }
                        }
                        @Override public void onFail(String detail) { emitFail("lan.ports", "failed", detail); }
                    });
                emit("lan.ports", new JSONObject().put("started", true));
            } catch (Exception e) {
                log("lan.ports threw " + e);
                streams.remove(id);
                String m = String.valueOf(e.getMessage());
                reply(id, false, null, "unavailable".equals(m) ? "unavailable" : "failed", m);
            }
            return;
        }
        if ("rf.frames".equals(action)) {
            JSONObject a;
            try { a = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson); }
            catch (Exception e) { streams.remove(id); reply(id, false, null, "failed", String.valueOf(e.getMessage())); return; }
            Ax56.frames(a, new Ax56.FrameSink() {
                @Override public void frame(JSONObject o) { emit("rf.frames", o); }
                @Override public void fail(String code, String detail) { emitFail("rf.frames", code, detail); }
            });
            return;
        }
        if ("share.incoming".equals(action)) {
            // The bytes another app shares in. The service that owns the source is MainActivity's intent
            // stream; the bridge only forwards, and Share holds a cold-start share until this registers.
            Share.subscribe((frame) -> {
                try { emit("share.incoming", frame); } catch (Exception ignored) { }
            });
            return;
        }
        if ("media.command".equals(action)) {
            // The return leg of the MediaSession polyfill — a lock-screen press, a notification button or a
            // headset key. Like location.watch the service owns the source and the bridge only forwards;
            // subscribing before media.show is not an error, it is a page that wired its handlers first.
            MediaService.sink = (cmd) -> {
                try { emit("media.command", new JSONObject().put("command", cmd)); } catch (Exception ignored) { }
            };
            return;
        }
        if ("godot.state".equals(action)) {
            if (!GodotLayer.PRESENT) { streams.remove(id); reply(id, false, null, "unavailable", "no engine in this build"); return; }
            GodotLayer.sink = (frame) -> emit("godot.state", frame);
            return;
        }
        // the mesh transport under the page (the `mesh` flavour; elsewhere MeshLayer answers `unavailable`)
        if ("mesh.peers".equals(action) || "mesh.messages".equals(action) || "mesh.receipts".equals(action)) {
            if (!MeshLayer.PRESENT) { streams.remove(id); reply(id, false, null, "unavailable", "no mesh in this build"); return; }
            if ("mesh.peers".equals(action)) MeshLayer.peers = (f) -> emit("mesh.peers", f);
            else if ("mesh.messages".equals(action)) MeshLayer.messages = (f) -> emit("mesh.messages", f);
            else MeshLayer.receipts = (f) -> emit("mesh.receipts", f);
            return;
        }
        if (!"location.watch".equals(action)) { reply(id, false, null, "unsupported", action); return; }
        // The service owns the listener; the bridge only forwards. If it is not running there is nothing
        // to forward yet, which is honest rather than an error: bg.start is what turns the tap on.
        BackgroundService.sink = (lat, lon, acc, at) -> {
            try { emit("location.watch", new JSONObject().put("lat", lat).put("lon", lon).put("acc", acc).put("at", at)); }
            catch (Exception ignored) { }
        };
    }

    /**
     * Run something only after the action's Android permissions are held, asking for them if they are
     * not. Before this, a call simply failed with `denied` and the user had to work out which of four
     * permissions was missing and find it in Settings — the shell knew the answer the whole time.
     */
    private static void withPermissions(String id, String action, Runnable then) {
        String[] need = Catalogue.androidOf(action);
        log("withPermissions " + action + " need=" + need.length);
        if (need.length == 0 || !(activity instanceof MainActivity)) { then.run(); return; }
        ((MainActivity) activity).grantPermissions(need, (granted) -> { log("permissions granted=" + granted); then.run(); });
    }

    private static void dispatch(String id, String action, String argsJson) {
        if (!allowed(action)) { reply(id, false, null, "unsupported", "capability not granted to this page"); return; }
        try {
            JSONObject args = Assets.resolve(activity, action, argsJson == null || argsJson.isEmpty() ? new JSONObject() : new JSONObject(argsJson));
            if ("system.info".equals(action)) { reply(id, true, systemInfo(), null, null); return; }
            if ("system.logs".equals(action)) { reply(id, true, new JSONObject().put("lines", logs()), null, null); return; }
            if ("system.grant".equals(action)) {
                final String perm = args.getString("permission");
                if (!(activity instanceof MainActivity)) { reply(id, false, null, "unavailable", "no host activity"); return; }
                ((MainActivity) activity).grantPermission(perm, (granted) -> {
                    try { reply(id, true, new JSONObject().put("state", granted ? "granted" : "denied"), null, null); }
                    catch (Exception e) { reply(id, false, null, "failed", String.valueOf(e.getMessage())); }
                });
                return;
            }
            if ("notify.show".equals(action)) { reply(id, true, Notifier.show(activity, args), null, null); return; }
            if ("notify.cancel".equals(action)) { reply(id, true, Notifier.cancel(activity, args), null, null); return; }
            if ("alarm.set".equals(action)) { reply(id, true, Alarms.set(activity, args), null, null); return; }
            if ("alarm.cancel".equals(action)) { reply(id, true, Alarms.cancel(activity, args), null, null); return; }
            if ("alarm.list".equals(action)) { reply(id, true, Alarms.list(activity), null, null); return; }
            if ("system.update".equals(action)) { reply(id, true, Updater.update(activity, args), null, null); return; }
            if (action.startsWith("assets.") || action.startsWith("scene.") || action.startsWith("trigger.")) { reply(id, true, local(activity, action, args), null, null); return; }
            if ("media.show".equals(action)) { reply(id, true, Media.show(activity, args), null, null); return; }
            if ("media.hide".equals(action)) { reply(id, true, Media.hide(activity), null, null); return; }
            if ("bg.start".equals(action)) { reply(id, true, Background.start(activity, args), null, null); return; }
            if ("bg.stop".equals(action)) { reply(id, true, Background.stop(activity), null, null); return; }
            if ("bg.status".equals(action)) { reply(id, true, Background.status(), null, null); return; }
            if ("wifi.scan".equals(action)) { reply(id, true, Radios.scan(activity), null, null); return; }
            if ("wifi.info".equals(action)) { reply(id, true, Radios.info(activity), null, null); return; }
            if ("cell.info".equals(action)) { reply(id, true, Radios.cells(activity), null, null); return; }
            if ("ble.state".equals(action)) { reply(id, true, Peripherals.state(activity), null, null); return; }
            if ("ble.advertise".equals(action)) {
                // Asynchronous by nature: startAdvertising returns immediately and the CONTROLLER answers
                // through the callback. Replying optimistically would tell the page it is on the air when
                // the radio may have refused the payload outright — and its five refusals are the
                // difference between "your bytes are too long" and "this phone cannot transmit at all".
                Peripherals.advertise(activity, args, new Peripherals.AdvSink() {
                    @Override public void onStarted(JSONObject o) { reply(id, true, o, null, null); }
                    @Override public void onFail(String code, String detail) { reply(id, false, null, code, detail); }
                });
                return;
            }
            if ("ble.advertiseRaw".equals(action)) {
                // Same asynchronous shape as ble.advertise — the controller answers through the callback.
                // The difference is entirely in Peripherals: this one assembles arbitrary vendor AD structures.
                Peripherals.advertiseRaw(activity, args, new Peripherals.AdvSink() {
                    @Override public void onStarted(JSONObject o) { reply(id, true, o, null, null); }
                    @Override public void onFail(String code, String detail) { reply(id, false, null, code, detail); }
                });
                return;
            }
            if ("ble.silence".equals(action)) { reply(id, true, Peripherals.silence(activity), null, null); return; }
            if ("usb.list".equals(action)) { reply(id, true, Peripherals.usb(activity), null, null); return; }
            if ("usb.open".equals(action)) { Usb.open(activity, args, usbSink(id, 0)); return; }
            if ("usb.close".equals(action)) { reply(id, true, UsbSession.close(args), null, null); return; }
            if (("usb.bulk".equals(action) || "usb.control".equals(action)) && args.has("session")) {
                int session = UsbSession.handle(args);
                UsbSession.transfer(session, "usb.bulk".equals(action), args, usbSink(id, session));
                return;
            }
            if ("usb.control".equals(action)) { reply(id, true, Usb.control(args), null, null); return; }
            if ("usb.bulk".equals(action)) { reply(id, true, Usb.bulk(args), null, null); return; }
            if ("usb.switch".equals(action)) { reply(id, true, Usb.switchMode(), null, null); return; }
            if ("usb.batch".equals(action)) { reply(id, true, Usb.batch(args), null, null); return; }
            if ("flash.run".equals(action)) {
                // Minutes of blocking work: FlashLayer answers from its own thread, so nothing replies here.
                FlashLayer.run(activity, args, (ok, value, code, detail) -> reply(id, ok, value, code, detail));
                return;
            }
            if ("rf.attach".equals(action)) {
                Ax56.attach(activity, args, new Ax56.Sink() {
                    @Override public void ok(JSONObject o) { reply(id, true, o, null, null); }
                    @Override public void fail(String code, String detail) { reply(id, false, null, code, detail); }
                });
                return;
            }
            if ("rf.detach".equals(action)) { reply(id, true, Ax56.detach(), null, null); return; }
            if ("rf.tx".equals(action)) {
                new Thread(() -> {
                    try { reply(id, true, Ax56.tx(args), null, null); }
                    catch (Exception e) { String m = String.valueOf(e.getMessage()); boolean un = "unavailable".equals(m); reply(id, false, null, un ? "unavailable" : "failed", un ? null : m); }
                }, "ax56-tx").start();
                return;
            }
            if ("rf.deauth".equals(action)) {
                new Thread(() -> {
                    try { reply(id, true, Ax56.deauth(args), null, null); }
                    catch (Exception e) { String m = String.valueOf(e.getMessage()); boolean un = "unavailable".equals(m); reply(id, false, null, un ? "unavailable" : "failed", un ? null : m); }
                }, "ax56-deauth").start();
                return;
            }
            if (action.startsWith("wmesh.")) { reply(id, false, null, "unavailable", "Wi-Fi mesh over 802.11 is not implemented in bridge 51"); return; }
            if ("files.grant".equals(action)) {
                if (!(activity instanceof MainActivity)) { reply(id, false, null, "unavailable", "no host activity"); return; }
                ((MainActivity) activity).pickTree((tree) -> {
                    try {
                        JSONObject o = new JSONObject().put("granted", tree != null);
                        if (tree != null) o.put("uri", tree.toString()).put("name", Files.label(tree));
                        reply(id, true, o, null, null);
                    } catch (Exception e) { reply(id, false, null, "failed", String.valueOf(e.getMessage())); }
                });
                return;
            }
            if ("system.settings".equals(action)) { reply(id, true, Sys.settings(activity, args), null, null); return; }
            if ("system.battery".equals(action)) { reply(id, true, Sys.battery(activity), null, null); return; }
            if ("system.audit".equals(action)) {
                new Thread(() -> {
                    try { reply(id, true, Audit.read(activity), null, null); }
                    catch (Exception e) { reply(id, false, null, "failed", String.valueOf(e.getMessage())); }
                }, "ms-audit").start();
                return;
            }
            if ("control.apps".equals(action)) {
                new Thread(() -> {
                    try { reply(id, true, Routes.read(activity, args), null, null); }
                    catch (Exception e) { reply(id, false, null, "failed", String.valueOf(e.getMessage())); }
                }, "ms-routes").start();
                return;
            }
            if ("calendar.add".equals(action)) { reply(id, true, Control.calendarAdd(activity, args), null, null); return; }
            if (action.startsWith("control.")) { reply(id, true, control(activity, action, args), null, null); return; }
            if ("share.target".equals(action)) { reply(id, true, Share.setTargets(activity, args), null, null); return; }
            if ("share.send".equals(action)) { reply(id, true, Share.send(activity, args), null, null); return; }
            if ("files.share".equals(action)) { reply(id, true, Files.share(activity, args), null, null); return; }
            if ("files.roots".equals(action)) { reply(id, true, Files.roots(activity), null, null); return; }
            if ("files.list".equals(action)) { reply(id, true, Files.list(activity, args), null, null); return; }
            if ("files.read".equals(action)) { reply(id, true, Files.read(activity, args), null, null); return; }
            if ("files.write".equals(action)) { reply(id, true, Files.write(activity, args), null, null); return; }
            if ("server.start".equals(action)) { reply(id, true, LanServer.start(activity, args), null, null); return; }
            if ("server.put".equals(action)) { reply(id, true, LanServer.put(args), null, null); return; }
            if ("server.stop".equals(action)) { reply(id, true, LanServer.stop(), null, null); return; }
            if ("server.status".equals(action)) { reply(id, true, LanServer.status(activity), null, null); return; }
            // the engine under the page (the `godot` flavour; elsewhere GodotLayer answers `unavailable`)
            if ("godot.start".equals(action)) { reply(id, true, GodotLayer.start(args, allowedOrigin), null, null); return; }
            if ("godot.stop".equals(action)) { reply(id, true, GodotLayer.stop(), null, null); return; }
            if ("godot.set".equals(action)) { reply(id, true, GodotLayer.set(args), null, null); return; }
            if ("godot.input".equals(action)) { reply(id, true, GodotLayer.input(args), null, null); return; }
            if ("godot.save".equals(action)) { reply(id, true, GodotLayer.save(args), null, null); return; }
            // the BLE mesh under the page (the `mesh` flavour; elsewhere MeshLayer answers `unavailable`)
            if ("mesh.start".equals(action)) { reply(id, true, MeshLayer.start(args, allowedOrigin), null, null); return; }
            if ("mesh.stop".equals(action)) { reply(id, true, MeshLayer.stop(), null, null); return; }
            if ("mesh.state".equals(action)) { reply(id, true, MeshLayer.state(), null, null); return; }
            if ("mesh.setNick".equals(action)) { reply(id, true, MeshLayer.setNick(args), null, null); return; }
            if ("mesh.sendPublic".equals(action)) { reply(id, true, MeshLayer.sendPublic(args), null, null); return; }
            if ("mesh.sendPrivate".equals(action)) { reply(id, true, MeshLayer.sendPrivate(args), null, null); return; }
            if ("mesh.bridge".equals(action)) { reply(id, true, MeshLayer.bridge(args), null, null); return; }
            if ("mesh.call".equals(action)) {
                new Thread(() -> {
                    try { reply(id, true, MeshLayer.call(args), null, null); }
                    catch (Exception e) { reply(id, false, null, "failed", String.valueOf(e.getMessage())); }
                }, "ms-mesh-call").start();
                return;
            }
            reply(id, false, null, "unsupported", action);
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            String code = ("denied".equals(m) || "unavailable".equals(m)) ? m : "failed";
            reply(id, false, null, code, code.equals("failed") ? m : null);
        }
    }

    /** The control-capability actions, each a small synchronous call. Shared by the WebView path and the
     *  loopback MCP server, which runs off the UI thread and so must not touch the bridge's reply plumbing. */
    static JSONObject control(android.content.Context ctx, String action, JSONObject args) throws Exception {
        switch (action) {
            case "control.brightness": return Control.brightness(ctx, args);
            case "control.volume":     return Control.volume(ctx, args);
            case "control.torch":      return Control.torch(ctx, args);
            case "control.vibrate":    return Control.vibrate(ctx, args);
            case "control.launch":     return Control.launch(ctx, args);
            case "control.open":       return Control.open(ctx, args);
            case "control.overlay":    return Control.overlay(ctx, args);
            case "control.apps":       return Routes.read(ctx, args);
            case "control.speak":      return Control.speak(ctx, args);
            case "control.clip":       return Control.clip(ctx, args);
            case "control.settings":   return Control.settings(ctx);
            case "control.filter":     return Control.filter(ctx, args);
            case "control.image":      return Control.image(ctx, args);
            case "control.scene":      return Control.scene(ctx, args);
            case "control.taps":       return Control.taps(ctx, args);
            case "control.zones":      return Control.zones(ctx, args);
            case "control.audio":      return Control.audio(ctx, args);
            case "control.events":     return Events.read(args);
            case "control.access":     return Control.access(ctx, args);
            case "control.nav":        return Control.nav(args);
            case "control.tap":        return Control.tap(args);
            case "control.swipe":      return Control.swipe(args);
            case "control.type":       return Control.type(args);
            case "control.screen":     return Control.screen(args);
            case "control.wake":       return Control.wake(ctx, args);
            case "control.run":        return Control.run(ctx, args);
            case "control.click":      return Control.click(args);
            case "control.scroll":     return Control.scroll(args);
            case "control.notifs":     return Control.notifs(args);
            case "control.foreground": return Control.foreground(args);
            case "control.record":     return Control.record(ctx, args);
            case "control.rotation":   return Control.rotation(ctx, args);
            case "control.ringer":     return Control.ringer(ctx, args);
            case "control.dnd":        return Control.dnd(ctx, args);
            case "control.media":      return Control.media(ctx, args);
            case "control.lock":       return Control.lock(ctx, args);
            case "control.contacts":   return Control.contacts(ctx, args);
            case "control.calendar":   return Control.calendar(ctx, args);
            case "control.call":       return Control.call(ctx, args);
            case "control.screenshot": return Control.screenshot(ctx, args);
            default: throw new Exception("unsupported");
        }
    }

    /** Dispatch ONE action synchronously and return its value, for the loopback MCP server. Read actions and
     *  the control capability only — nothing that needs the WebView or a permission dialog, because this
     *  answers a socket, not a page. */
    static JSONObject local(android.content.Context ctx, String action, JSONObject args) throws Exception {
        args = Assets.resolve(ctx, action, args);
        if (action.startsWith("control.")) return control(ctx, action, args);
        if ("calendar.add".equals(action)) return Control.calendarAdd(ctx, args);
        switch (action) {
            case "system.audit":   return Audit.read(ctx);
            case "system.info":    return systemInfo();
            case "system.battery": return Sys.battery(ctx);
            case "wifi.info":      return Radios.info(ctx);
            case "mesh.state":     return MeshLayer.state();
            case "mesh.call":      return MeshLayer.call(args);
            case "assets.has":     return Assets.has(ctx, args);
            case "assets.put":     return Assets.put(ctx, args);
            case "assets.get":     return Assets.get(ctx, args);
            case "scene.save":     return Scenes.save(ctx, args);
            case "scene.list":     return Scenes.list(ctx);
            case "scene.drop":     return Scenes.drop(ctx, args);
            case "scene.run":      return Scenes.run(ctx, args);
            case "trigger.set":    return Scenes.setTrigger(ctx, args);
            case "trigger.list":   return Scenes.listTriggers(ctx);
            case "trigger.drop":   return Scenes.dropTrigger(ctx, args);
            default: throw new Exception("unsupported");
        }
    }

    private static JSONObject systemInfo() throws Exception {
        JSONObject o = new JSONObject();
        o.put("bridge", BRIDGE_VERSION);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("release", Build.VERSION.RELEASE);
        o.put("model", Build.MODEL);
        o.put("pkg", activity == null ? "" : activity.getPackageName());
        // What THIS apk actually grants, straight from the bridge config baked into it. A refusal was
        // indistinguishable from a missing implementation without this, and that cost a device round-trip.
        o.put("caps", capabilities);
        o.put("locationOn", Peripherals.locationOn(activity));
        // Which Android permissions this app actually HOLDS. Without it a tile can only report whether
        // the bridge carries a capability, which is why every one of them showed green while cell.info
        // was refused. Full / partial / none is a fact about these, not about the bridge.
        if (activity instanceof MainActivity) {
            JSONObject perms = new JSONObject();
            for (java.util.Map.Entry<String, Boolean> e : ((MainActivity) activity).permissionReport().entrySet()) {
                perms.put(e.getKey(), e.getValue());
            }
            o.put("perms", perms);
        }
        if (activity != null) {
            try {
                android.content.pm.PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
                o.put("version", pi.versionName);
                o.put("build", Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode);
                o.put("installed", pi.lastUpdateTime);   // which build you are holding, not which one exists
            } catch (Exception ignored) { }
        }
        // Every catalogue action this build does NOT answer. `os` surfaces it, so a drift between the
        // catalogue and this switch is visible on the device instead of being discovered by a user.
        JSONArray missing = new JSONArray();
        for (String a : Catalogue.ACTIONS) if (!handles(a)) missing.put(a);
        o.put("missing", missing);
        return o;
    }

    private static boolean handles(String action) {
        return action.equals("system.info") || action.equals("system.update") || action.equals("system.grant")
            || action.equals("system.logs") || action.equals("system.settings") || action.equals("system.battery")
            || action.equals("system.audit") || action.startsWith("control.")
            || action.startsWith("notify.") || action.startsWith("alarm.")
            || action.startsWith("bg.") || action.equals("location.watch")
            || action.startsWith("wifi.") || action.equals("cell.info")
            || action.startsWith("ble.") || action.startsWith("usb.") || action.startsWith("rf.")
            || action.startsWith("wmesh.") || action.equals("calendar.add")
            || action.startsWith("server.") || action.startsWith("files.") || action.startsWith("lan.")
            || action.startsWith("share.") || action.startsWith("scene.") || action.startsWith("trigger.")
            || (GodotLayer.PRESENT && action.startsWith("godot."))
            || (FlashLayer.PRESENT && action.startsWith("flash."));
    }

    /**
     * Small replies and subscription events. Scoped USB data travels over its own message port.
     *
     * It prefers a direct call into the page: an event dispatch has more between the shell and the
     * listener, and the evening this cost was spent because a malformed CustomEvent threw silently
     * inside evaluateJavascript, where nothing reports it.
     */
    private static String deliverJs(JSONObject msg) {
        return "(function(m){ if (window.__msShellReply) { window.__msShellReply(m); }"
             + " else { window.dispatchEvent(new CustomEvent('msShell:reply', { detail: m })); } })("
             + msg.toString() + ")";
    }

    /** Emit one frame of a subscription — same envelope, plus the flag that says "do not settle". */
    private static void stream(final String id, final JSONObject value) {
        // The last unmeasured hop: a frame can be built, and still never reach the page. Every 25th, not
        // every one — a BLE scan emits ten frames a second and flushed a 200-line ring in twenty seconds,
        // which is how a LAN sweep's own log lines were gone before anyone could read them. The count is
        // in the line, so the rate is still visible.
        int n = frames.incrementAndGet();
        // the first frames of every subscription are logged whole (a stream that starts and a stream that never
        // does look the same otherwise), then every 25th — a BLE scan emits ten a second
        int k = perId.merge(id, 1, Integer::sum);
        if (k <= 3 || n % 25 == 1) log("stream #" + n + " -> " + id + " subs=" + streams.size() + " web=" + (web != null) + " " + value);
        if (web == null || activity == null) { log("stream DROPPED: no web/activity"); return; }
        try {
            final JSONObject msg = new JSONObject().put("id", id).put("ok", true).put("stream", true).put("value", value);
            final String js = deliverJs(msg);
            activity.runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
        } catch (Exception ignored) { }
    }

    private static Usb.OpenSink usbSink(final String id, final int session) {
        final Object page = usbPage;
        return new Usb.OpenSink() {
            @Override public void ok(JSONObject o) {
                int opened = session == 0 ? o.optInt("session", 0) : 0;
                if (opened == 0) { reply(id, true, o, null, null, page, session); return; }
                if (page == null || page != usbPage || web == null || !UsbSession.matches(opened)) return;
                UsbReplies.open(web, allowedOrigin, opened, () -> {
                    if (page != usbPage) return;
                    if (!UsbSession.matches(opened)) { fail("unavailable", "stale usb session"); return; }
                    reply(id, true, o, null, null, page, 0);
                }, () -> {
                    if (page != usbPage) return;
                    if (UsbSession.matches(opened)) UsbSession.release();
                    fail("failed", "usb reply channel");
                });
            }
            @Override public void fail(String code, String detail) { reply(id, false, null, code, detail, page, session); }
        };
    }

    /** Settle one request in the page. `stream` is reserved for subscribe, which bridge 1 has none of. */
    private static void reply(final String id, final boolean ok, final JSONObject value, final String code, final String detail) {
        reply(id, ok, value, code, detail, null, 0);
    }

    private static void reply(final String id, final boolean ok, final JSONObject value, final String code, final String detail,
                              final Object page, final int session) {
        if (page != null && page != usbPage) return;
        final Activity host = activity;
        if (web == null || host == null) return;
        try {
            final JSONObject msg = new JSONObject();
            msg.put("id", id);
            msg.put("ok", ok);
            if (value != null) msg.put("value", value);
            if (code != null) msg.put("code", code);
            if (detail != null) msg.put("detail", detail);
            final String payload = session != 0 && ok ? msg.toString() : deliverJs(msg);
            host.runOnUiThread(() -> {
                if (web == null || (page != null && page != usbPage)) return;
                if (session != 0 && !UsbSession.matches(session)) {
                    reply(id, false, null, "unavailable", "stale usb session");
                    return;
                }
                if (session != 0 && ok) {
                    if (!UsbReplies.send(session, payload)) {
                        UsbSession.release();
                        reply(id, false, null, "unavailable", "usb reply channel closed");
                    }
                    return;
                }
                web.evaluateJavascript(payload, null);
            });
        } catch (Exception ignored) {
            // A reply we cannot even encode: the promise stays pending rather than settling with a lie.
        }
    }
}
