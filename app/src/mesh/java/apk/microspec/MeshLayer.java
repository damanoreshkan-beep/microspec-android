package apk.microspec;

import android.content.Context;
import android.widget.FrameLayout;

import com.bitchat.android.mesh.BluetoothMeshDelegate;
import com.bitchat.android.mesh.BluetoothMeshService;
import com.bitchat.android.model.BitchatFilePacket;
import com.bitchat.android.model.BitchatMessage;
import com.bitchat.android.services.AppStateStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bitchat BLE-mesh transport UNDER the page (the `mesh` flavour, 2026-09-07). Mirrors GodotLayer: static
 * call sites in ShellBridge, a no-op twin in src/nomesh for the flavours that do not vendor the transport, so
 * the bridge answers `unavailable` there and this build reports the capability honestly.
 *
 * The transport is the vendored bitchat stack (com.bitchat.android.**, Unlicense) proven interoperable with
 * stock bitchat, both directions, on the box (docs/research/ble-mesh-build.md §5.5). This class is the ONLY
 * new code between it and the shell: it starts BluetoothMeshService, registers as its delegate, and turns the
 * delegate's callbacks into the mesh.peers / mesh.messages / mesh.receipts streams the page subscribes to.
 * Nothing here is protocol — relay, TTL, dedup, fragments and Noise all stay in the vendored code.
 */
final class MeshLayer {
    static final boolean PRESENT = true;

    /** A native-pushed stream sink; ShellBridge sets these when the page subscribes, clears them when it stops. */
    interface Ev { void on(JSONObject frame); }
    static Ev peers;      // mesh.peers    → { peers: [ { peerID, nick } ] }
    static Ev messages;   // mesh.messages → { kind, fromPeerID, nick, text, ts }
    static Ev receipts;   // mesh.receipts → { msgId, state }

    private static MainActivity activity;
    private static BluetoothMeshService svc;

    static void attach(MainActivity a, FrameLayout root) { activity = a; appCtx = a.getApplicationContext(); }

    private static volatile Context appCtx;

    static void context(Context c) { appCtx = c.getApplicationContext(); }

    private static Context app() { return activity != null ? activity.getApplicationContext() : appCtx; }
    // Proof that the auto-start above worked (2026-09-07, box, emulator-5554 vs stock bitchat 5556):
    //   OUR shell: BluetoothMeshService peer 1a8de71627bc9523 · onServiceAdded f47b5e2d status=0 · Advertising started
    //   stock bitchat: "Updated verified peer: 1a8de71627bc9523" + "Verified announce"
    // The production shell meshes, both directions. The page now drives start via the bridge (mesh.start).

    // ---- calls (mesh.*) ----------------------------------------------------------------------------
    static JSONObject start(JSONObject args, String allowedOrigin) throws Exception {
        if (svc == null) {
            Context app = app();
            String nick = args != null ? args.optString("nick", "") : "";
            if (!nick.isEmpty()) AppStateStore.INSTANCE.setNickname(nick);
            svc = new BluetoothMeshService(app);
            svc.setDelegate(DELEGATE);
            svc.startServices();
            watch(app);
            Node.remember(app, "mesh", true);
        }
        return new JSONObject().put("peerID", svc.getMyPeerID()).put("nick", AppStateStore.INSTANCE.getNickname().getValue());
    }

    // A dead Bluetooth stack under a running service leaves it answering nothing while state() still says
    // running: measured 2026-12-20 on the S22, every GATT notification failed with DeadObjectException and
    // the other phone saw zero peers until the mesh was restarted by hand. The service is rebuilt when the
    // adapter comes back on and when the transport reports the dead stack; a restart that is followed by
    // more dead-stack errors before any peer appears is not repeated past three, and the next adapter ON
    // starts the count again.
    private static volatile boolean watching = false;
    private static volatile boolean restarting = false;
    private static volatile int deadRestarts = 0;

    private static void watch(Context app) {
        com.bitchat.android.mesh.MeshHealth.setOnStackLost(() -> { if (deadRestarts < 3) { deadRestarts++; restart("dead stack"); } });
        if (watching) return;
        watching = true;
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, android.content.Intent i) {
                if (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1) == android.bluetooth.BluetoothAdapter.STATE_ON) {
                    deadRestarts = 0;
                    restart("adapter on");
                }
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED);
        if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(r, f);
    }

    private static void restart(String why) {
        if (svc == null || restarting) return;
        restarting = true;
        Thread t = new Thread(() -> {
            try {
                BluetoothMeshService old = svc;
                if (old == null) return;
                try { old.stopServices(); } catch (Exception ignore) {}
                BluetoothMeshService s = new BluetoothMeshService(app());
                s.setDelegate(DELEGATE);
                s.startServices();
                svc = s;
                ShellBridge.log("mesh restarted: " + why);
            } catch (Exception e) {
                ShellBridge.log("mesh restart " + e);
            } finally {
                restarting = false;
            }
        }, "ms-mesh-restart");
        t.setDaemon(true);
        t.start();
    }

    // bitchat's PowerManager treats a backgrounded app as idle and stops both the BLE scan and the
    // advertising set; measured 2026-12-20 on the S22: the moment the OS app left the screen the log read
    // "mode=POWER_SAVER, background=true", "BLE scan stopped", "Stop AdvertingSet", and the other phone lost
    // it for good. A mesh bridge exists to be reached while the app is out of sight, so while it is on the
    // power profile is the foreground one and a foreground service keeps the process alive.
    private static volatile boolean held = false;

    private static void hold(boolean on) {
        Context app = app();
        com.bitchat.android.mesh.PowerManager.Companion.getInstance(app).setHeld(on);
        if (on == held) return;
        held = on;
        try {
            if (on) Background.start(app, new JSONObject().put("title", "Mesh bridge").put("body", "Reachable over Bluetooth"));
            else Background.stop(app);
        } catch (Exception e) {
            ShellBridge.log("mesh hold " + e);
        }
    }

    static JSONObject stop() throws Exception {
        Context app = app();
        halt();
        Node.remember(app, "mesh", false);
        Node.remember(app, "bridge", false);
        return new JSONObject().put("running", false);
    }

    private static void halt() {
        if (held) hold(false);
        bridgeOn = false;
        if (svc != null) { try { svc.stopServices(); } catch (Exception ignore) {} svc = null; }
    }

    static JSONObject state() throws Exception {
        BluetoothMeshService s = svc;
        boolean running = s != null;
        Map<String, String> nicks = running ? s.getPeerNicknames() : java.util.Collections.emptyMap();
        JSONArray peers = new JSONArray();
        for (Map.Entry<String, String> e : nicks.entrySet()) peers.put(new JSONObject().put("peerID", e.getKey()).put("nick", e.getValue()));
        return new JSONObject().put("running", running).put("peerCount", nicks.size())
            .put("myPeerID", running ? s.getMyPeerID() : "")
            .put("nick", AppStateStore.INSTANCE.getNickname().getValue())
            .put("bridge", running && bridgeOn)
            .put("peers", peers);
    }

    private static final String MARK = "{\"msbr\":";
    private static final int MAX_FRAME = 250;
    private static final int SLICE = 200;
    private static final int WINDOW = 32;
    private static final int MAX_PARTS = 40000;
    private static final int NEED_MAX = 30;
    private static final long SYNC_WAIT_MS = 10000;
    private static final long STALE_MS = 900000;
    private static final long REPLY_MS = 900000;
    private static final int CALL_TIMEOUT_S = 300;
    // Above this an envelope rides bitchat's own encrypted FILE_TRANSFER (one Noise payload, fragmented at the
    // link MTU) instead of 200-char private messages: measured 2026-12-20 S25→S22, a 52 KB envelope took 59 s
    // as private messages, each one also drawing a delivery ACK and 174 out-of-order Noise decrypt failures.
    private static final int FILE_MIN = 1024;
    // bitchat refuses private media past MAX_FRAGMENTS_PER_ID (256) × MAX_FRAGMENT_SIZE (469) ≈ 120 KB of
    // content before TLV and Noise overhead; a larger envelope keeps the private-message path.
    private static final int FILE_MAX = 110000;
    private static final String FILE_PREFIX = "msbr-";
    private static final String FILE_MIME = "application/x-msbr";

    private static volatile boolean bridgeOn = false;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Inbound {
        final String[] parts; int have; long touched; boolean done;
        Inbound(int n) { parts = new String[n]; touched = System.currentTimeMillis(); }
    }
    private static final class Outbound { JSONArray need; int upto = -1; }
    private static final class Slot { JSONObject reply; }

    private static final Map<String, Inbound> INBOUND = new ConcurrentHashMap<>();
    private static final Map<String, Long> DONE = new ConcurrentHashMap<>();
    private static final Map<String, Outbound> OUTBOUND = new ConcurrentHashMap<>();
    private static final Map<String, Slot> PENDING = new ConcurrentHashMap<>();

    static JSONObject bridge(JSONObject args) throws Exception {
        boolean on = args != null && args.optBoolean("on", false);
        BluetoothMeshService s = svc;
        if (on && s == null) throw new Exception("mesh not started");
        bridgeOn = on;
        hold(on);
        Node.remember(app(), "bridge", on);
        JSONObject o = new JSONObject().put("on", on);
        if (on) {
            o.put("token", LanServer.tokenOf(app()))
                .put("peerID", s.getMyPeerID())
                .put("nick", AppStateStore.INSTANCE.getNickname().getValue());
        }
        return o;
    }

    static JSONObject call(JSONObject args) throws Exception {
        BluetoothMeshService s = svc;
        if (s == null) throw new Exception("mesh not started");
        String peer = args.optString("peer", "");
        String name = args.optString("name", "");
        if (peer.isEmpty() || name.isEmpty()) throw new Exception("peer and name are required");
        int timeout = args.optInt("timeout", CALL_TIMEOUT_S);
        long deadline = System.currentTimeMillis() + 1000L * Math.max(1, timeout);
        session(s, peer, deadline);
        String id = randomId();
        JSONObject callArgs = args.optJSONObject("args");
        JSONObject env = new JSONObject().put("msbr", 1).put("id", id)
            .put("tok", args.optString("tok", "")).put("name", name)
            .put("args", callArgs == null ? new JSONObject() : callArgs);
        String key = peer + "/" + id;
        Slot slot = new Slot();
        PENDING.put(key, slot);
        try {
            send(peer, "q" + id, env.toString(), deadline);
            JSONObject reply;
            synchronized (slot) {
                while (slot.reply == null) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) throw new Exception("timeout waiting for the peer's result");
                    slot.wait(wait);
                }
                reply = slot.reply;
            }
            if (!reply.optBoolean("ok", false)) throw new Exception(reply.optString("err", "failed"));
            JSONObject r = reply.optJSONObject("result");
            return r == null ? new JSONObject() : r;
        } finally {
            PENDING.remove(key);
        }
    }

    private static void session(BluetoothMeshService s, String peer, long deadline) throws Exception {
        if (s.hasEstablishedSession(peer)) return;
        if (!s.getPeerNicknames().containsKey(peer)) throw new Exception("peer not reachable: " + peer);
        s.initiateNoiseHandshake(peer);
        long again = System.currentTimeMillis() + SYNC_WAIT_MS;
        while (!s.hasEstablishedSession(peer)) {
            long now = System.currentTimeMillis();
            if (now >= deadline) throw new Exception("no Noise session with " + peer);
            if (now >= again) { s.initiateNoiseHandshake(peer); again = now + SYNC_WAIT_MS; }
            Thread.sleep(200);
        }
    }

    private static String randomId() {
        byte[] b = new byte[5];
        RANDOM.nextBytes(b);
        StringBuilder hex = new StringBuilder();
        for (byte x : b) hex.append(String.format("%02x", x));
        return hex.toString();
    }

    private static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static String partFrame(String tid, int k, int n, String d, int sync) throws Exception {
        JSONObject f = new JSONObject().put("msbr", 1).put("id", tid).put("part", k).put("of", n);
        if (sync >= 0) f.put("s", sync);
        return f.put("d", d).toString();
    }

    private static List<String> slices(String tid, String payload) throws Exception {
        List<String> out = new ArrayList<>();
        int i = 0;
        int len = payload.length();
        while (i < len) {
            int take = Math.min(SLICE, len - i);
            while (true) {
                int end = i + take;
                if (end < len && take > 1 && Character.isHighSurrogate(payload.charAt(end - 1))) { take--; continue; }
                String d = payload.substring(i, end);
                if (take == 1 || bytes(partFrame(tid, MAX_PARTS, MAX_PARTS, d, MAX_PARTS)) <= MAX_FRAME) {
                    out.add(d);
                    i = end;
                    break;
                }
                take = Math.max(1, take - Math.max(1, take / 8));
            }
        }
        if (out.isEmpty()) out.add("");
        return out;
    }

    private static void frame(String peer, String text) {
        BluetoothMeshService s = svc;
        if (s == null) return;
        String nick = s.getPeerNicknames().containsKey(peer) ? s.getPeerNicknames().get(peer) : peer;
        s.sendPrivateMessage(text, peer, nick, null);
    }

    private static void send(String peer, String tid, String payload, long deadline) throws Exception {
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        BluetoothMeshService s = svc;
        if (s != null && body.length > FILE_MIN && body.length <= FILE_MAX) {
            s.sendFilePrivate(peer, new BitchatFilePacket(FILE_PREFIX + tid, body.length, FILE_MIME, body));
            return;
        }
        List<String> parts = slices(tid, payload);
        int n = parts.size();
        if (n > MAX_PARTS) throw new Exception("body too large for the mesh");
        String key = peer + "/" + tid;
        Outbound out = new Outbound();
        OUTBOUND.put(key, out);
        try {
            int sent = 0;
            while (sent < n) {
                int upto = Math.min(n, sent + WINDOW);
                for (int k = sent; k < upto; k++) frame(peer, partFrame(tid, k, n, parts.get(k), k == upto - 1 ? upto : -1));
                JSONArray need = awaitNeed(peer, tid, out, upto, n, deadline);
                while (need.length() > 0) {
                    for (int j = 0; j < need.length(); j++) {
                        int k = need.optInt(j, -1);
                        if (k >= 0 && k < n) frame(peer, partFrame(tid, k, n, parts.get(k), j == need.length() - 1 ? upto : -1));
                    }
                    need = awaitNeed(peer, tid, out, upto, n, deadline);
                }
                sent = upto;
            }
        } finally {
            OUTBOUND.remove(key);
        }
    }

    private static JSONArray awaitNeed(String peer, String tid, Outbound out, int upto, int n, long deadline) throws Exception {
        synchronized (out) {
            while (true) {
                if (out.need != null && out.upto == upto) {
                    JSONArray r = out.need;
                    out.need = null;
                    return r;
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new Exception("timeout sending to " + peer);
                long until = System.currentTimeMillis() + Math.min(SYNC_WAIT_MS, left);
                while (!(out.need != null && out.upto == upto)) {
                    long wait = until - System.currentTimeMillis();
                    if (wait <= 0) break;
                    out.wait(wait);
                }
                if (!(out.need != null && out.upto == upto)) {
                    frame(peer, new JSONObject().put("msbr", 1).put("id", tid).put("sync", upto).put("of", n).toString());
                }
            }
        }
    }

    private static boolean consume(BitchatMessage m) {
        String text = m.getContent();
        if (text != null && m.isPrivate() && text.startsWith("/") && new java.io.File(text).getName().startsWith(FILE_PREFIX)) {
            java.io.File f = new java.io.File(text);
            String peer = m.getSenderPeerID();
            try {
                byte[] b = new byte[(int) f.length()];
                try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) { in.readFully(b); }
                if (peer != null && !peer.isEmpty()) deliver(peer, new String(b, StandardCharsets.UTF_8));
            } catch (Exception e) {
                ShellBridge.log("mesh bridge file " + e);
            } finally {
                f.delete();
            }
            return true;
        }
        if (text == null || !text.startsWith(MARK)) return false;
        if (!m.isPrivate()) return true;
        String peer = m.getSenderPeerID();
        if (peer == null || peer.isEmpty()) return true;
        try { onFrame(peer, new JSONObject(text)); } catch (Exception e) { ShellBridge.log("mesh bridge frame " + e); }
        return true;
    }

    private static void onFrame(String peer, JSONObject f) throws Exception {
        if (f.optInt("msbr", 0) != 1) return;
        String tid = f.optString("id", "");
        if (tid.isEmpty() || tid.length() > 24) return;
        prune();
        String key = peer + "/" + tid;
        if (f.has("need")) {
            Outbound out = OUTBOUND.get(key);
            if (out == null) return;
            synchronized (out) {
                out.need = f.optJSONArray("need") == null ? new JSONArray() : f.optJSONArray("need");
                out.upto = f.optInt("upto", -1);
                out.notifyAll();
            }
            return;
        }
        int n = f.optInt("of", 0);
        if (n < 1 || n > MAX_PARTS) return;
        if (f.has("sync")) { needReply(peer, tid, key, n, f.optInt("sync", n)); return; }
        int k = f.optInt("part", -1);
        if (k < 0 || k >= n) return;
        if (!DONE.containsKey(key)) {
            Inbound in = INBOUND.computeIfAbsent(key, x -> new Inbound(n));
            if (in.parts.length != n) return;
            String payload = null;
            synchronized (in) {
                in.touched = System.currentTimeMillis();
                if (in.parts[k] == null) { in.parts[k] = f.optString("d", ""); in.have++; }
                if (in.have == n && !in.done) {
                    in.done = true;
                    StringBuilder sb = new StringBuilder();
                    for (String p : in.parts) sb.append(p);
                    payload = sb.toString();
                }
            }
            if (payload != null) {
                DONE.put(key, System.currentTimeMillis());
                INBOUND.remove(key);
                deliver(peer, payload);
            }
        }
        if (f.has("s")) needReply(peer, tid, key, n, f.optInt("s", n));
    }

    private static void needReply(String peer, String tid, String key, int n, int upto) throws Exception {
        upto = Math.max(0, Math.min(upto, n));
        JSONArray need = new JSONArray();
        if (!DONE.containsKey(key)) {
            Inbound in = INBOUND.computeIfAbsent(key, x -> new Inbound(n));
            synchronized (in) {
                for (int k = 0; k < upto && k < in.parts.length && need.length() < NEED_MAX; k++) if (in.parts[k] == null) need.put(k);
            }
        }
        frame(peer, new JSONObject().put("msbr", 1).put("id", tid).put("upto", upto).put("need", need).toString());
    }

    private static void prune() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Inbound> e : INBOUND.entrySet()) if (now - e.getValue().touched > STALE_MS) INBOUND.remove(e.getKey());
        for (Map.Entry<String, Long> e : DONE.entrySet()) if (now - e.getValue() > STALE_MS) DONE.remove(e.getKey());
    }

    private static void deliver(String peer, String payload) {
        JSONObject env;
        try { env = new JSONObject(payload); } catch (Exception e) { return; }
        String id = env.optString("id", "");
        if (id.isEmpty()) return;
        if (env.has("name")) {
            Thread t = new Thread(() -> serve(peer, id, env), "ms-mesh-serve");
            t.setDaemon(true);
            t.start();
            return;
        }
        Slot slot = PENDING.get(peer + "/" + id);
        if (slot == null) return;
        synchronized (slot) { slot.reply = env; slot.notifyAll(); }
    }

    private static void serve(String peer, String id, JSONObject env) {
        JSONObject reply;
        try {
            reply = new JSONObject().put("msbr", 1).put("id", id);
            try {
                if (!bridgeOn) throw new Exception("the mesh bridge is off on this device");
                android.content.Context ctx = app();
                String tok = env.optString("tok", "");
                if (!MessageDigest.isEqual(tok.getBytes(StandardCharsets.UTF_8), LanServer.tokenOf(ctx).getBytes(StandardCharsets.UTF_8))) throw new Exception("unauthorized");
                String name = env.optString("name", "");
                String action = name.indexOf('.') >= 0 ? name : Mcp.actionOf(name);
                if (action == null || action.startsWith("mesh.")) throw new Exception("unknown tool: " + name);
                JSONObject args = env.optJSONObject("args");
                JSONObject value = ShellBridge.local(ctx, action, args == null ? new JSONObject() : args);
                reply.put("ok", true).put("result", value);
            } catch (Exception e) {
                reply.put("ok", false).put("err", String.valueOf(e.getMessage()));
            }
            send(peer, "r" + id, reply.toString(), System.currentTimeMillis() + REPLY_MS);
        } catch (Exception e) {
            ShellBridge.log("mesh bridge reply " + e);
        }
    }

    static JSONObject setNick(JSONObject args) throws Exception {
        String name = args != null ? args.optString("name", "") : "";
        if (!name.isEmpty()) AppStateStore.INSTANCE.setNickname(name);
        return new JSONObject().put("nick", AppStateStore.INSTANCE.getNickname().getValue());
    }

    static JSONObject sendPublic(JSONObject args) throws Exception {
        if (svc == null) throw new Exception("not started");
        String text = args.optString("text", "");
        if (!text.isEmpty()) svc.sendMessage(text, java.util.Collections.emptyList(), null);
        return new JSONObject().put("ok", true);
    }

    static JSONObject sendPrivate(JSONObject args) throws Exception {
        if (svc == null) throw new Exception("not started");
        String peerID = args.optString("peerID", "");
        String text = args.optString("text", "");
        String nick = svc.getPeerNicknames().containsKey(peerID) ? svc.getPeerNicknames().get(peerID) : peerID;
        if (!peerID.isEmpty() && !text.isEmpty()) svc.sendPrivateMessage(text, peerID, nick, null);
        return new JSONObject().put("ok", true);
    }

    // ---- the delegate: the transport's callbacks → the page's streams -------------------------------
    private static void post(Ev sink, JSONObject frame) {
        MainActivity a = activity;
        if (sink == null || a == null) return;
        a.runOnUiThread(() -> { try { sink.on(frame); } catch (Exception ignore) {} });
    }
    private static JSONObject msgFrame(BitchatMessage m) throws Exception {
        return new JSONObject()
            .put("msgId", m.getId())
            .put("kind", m.isPrivate() ? "private" : "public")
            .put("fromPeerID", m.getSenderPeerID() == null ? "" : m.getSenderPeerID())
            .put("nick", m.getSender())
            .put("text", m.getContent())
            .put("ts", m.getTimestamp().getTime());
    }

    private static final BluetoothMeshDelegate DELEGATE = new BluetoothMeshDelegate() {
        @Override public void didReceiveMessage(BitchatMessage message) {
            if (consume(message)) return;
            try { post(messages, msgFrame(message)); } catch (Exception ignore) {}
        }
        @Override public void didUpdatePeerList(java.util.List<String> ids) {
            if (!ids.isEmpty()) deadRestarts = 0;
            try {
                Map<String, String> nicks = svc != null ? svc.getPeerNicknames() : java.util.Collections.emptyMap();
                JSONArray arr = new JSONArray();
                for (String id : ids) arr.put(new JSONObject().put("peerID", id).put("nick", nicks.containsKey(id) ? nicks.get(id) : id));
                post(peers, new JSONObject().put("peers", arr));
            } catch (Exception ignore) {}
        }
        @Override public void didReceiveChannelLeave(String channel, String fromPeer) { }
        @Override public void didReceiveDeliveryAck(String messageID, String recipientPeerID) {
            try { post(receipts, new JSONObject().put("msgId", messageID).put("state", "delivered")); } catch (Exception ignore) {}
        }
        @Override public void didReceiveReadReceipt(String messageID, String recipientPeerID) {
            try { post(receipts, new JSONObject().put("msgId", messageID).put("state", "read")); } catch (Exception ignore) {}
        }
        // Kotlin interface defaults are not visible as Java defaults without -Xjvm-default=all, and
        // BluetoothMeshDelegate re-declares these two as abstract — so a Java implementor must override them.
        @Override public void didReceiveVerifyChallenge(String peerID, byte[] payload, long timestampMs) { }
        @Override public void didReceiveVerifyResponse(String peerID, byte[] payload, long timestampMs) { }
        @Override public void didResolvePrivateMediaPolicy(String peerID) { }
        @Override public String decryptChannelMessage(byte[] encryptedContent, String channel) { return null; }
        @Override public String getNickname() { return AppStateStore.INSTANCE.getNickname().getValue(); }
        @Override public boolean isFavorite(String peerID) { return false; }
    };

    // lifecycle hooks MainActivity forwards (parity with GodotLayer; the transport needs none of them today)
    static void onStart() { } static void onResume() { } static void onPause() { } static void onStop() { }
    static void onDestroy() {
        activity = null;
        if (!bridgeOn) halt();
    }
    static boolean onBackPressed() { return false; }
    static void onRequestPermissionsResult(int code, String[] p, int[] r) { }
    static void onActivityResult(int code, int resultCode, android.content.Intent data) { }
}
