package apk.microspec;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class Scenes {
    private Scenes() {}

    private static final UUID SERVICE_UUID = UUID.fromString("d3b9a8c0-1f2e-4a6b-9c3d-7e5f0a1b2c3d");
    private static final UUID CHAR_UUID = UUID.fromString("d3b9a8c1-1f2e-4a6b-9c3d-7e5f0a1b2c3d");
    private static final UUID LIST_CHAR_UUID = UUID.fromString("d3b9a8c2-1f2e-4a6b-9c3d-7e5f0a1b2c3d");
    private static final UUID RUN_CHAR_UUID = UUID.fromString("d3b9a8c3-1f2e-4a6b-9c3d-7e5f0a1b2c3d");
    private static final long DEBOUNCE_MS = 3000;

    private static volatile BluetoothGattServer server;
    private static volatile AdvertiseCallback adv;
    private static volatile boolean listening;
    private static volatile Context appCtx;
    private static volatile byte[] listBytes = new byte[0];
    private static final Map<String, Long> lastRun = new ConcurrentHashMap<>();

    private static SharedPreferences scenes(Context c) {
        return c.getApplicationContext().getSharedPreferences("ms-scenes", Context.MODE_PRIVATE);
    }

    private static SharedPreferences triggers(Context c) {
        return c.getApplicationContext().getSharedPreferences("ms-triggers", Context.MODE_PRIVATE);
    }

    private static String sceneId(JSONObject args) throws Exception {
        String id = args.optString("id", "");
        if (!id.matches("[A-Za-z0-9._-]{1,64}")) throw new Exception("badId");
        return id;
    }

    private static String beaconId(String b) throws Exception {
        if (!b.matches("[!-~]{1,20}")) throw new Exception("badBeacon");
        return b;
    }

    private static JSONArray stepsOf(String raw) throws Exception {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("[")) return new JSONArray(s);
        return new JSONObject(s).getJSONArray("steps");
    }

    static JSONObject save(Context ctx, JSONObject args) throws Exception {
        String id = sceneId(args);
        JSONArray steps = args.optJSONArray("steps");
        if (steps == null || steps.length() == 0) throw new Exception("noSteps");
        JSONObject rec = new JSONObject().put("steps", steps);
        String name = args.optString("name", "");
        String desc = args.optString("desc", "");
        if (!name.isEmpty()) rec.put("name", name);
        if (!desc.isEmpty()) rec.put("desc", desc);
        if (!scenes(ctx).edit().putString(id, rec.toString()).commit()) throw new Exception("storeFailed");
        listen(ctx);
        return new JSONObject().put("id", id).put("steps", steps.length()).put("name", name).put("desc", desc);
    }

    static JSONObject list(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(scenes(ctx).getAll()).entrySet()) {
            String raw = String.valueOf(e.getValue());
            int n = 0;
            String name = "";
            String desc = "";
            try {
                String s = raw.trim();
                if (s.startsWith("[")) {
                    n = new JSONArray(s).length();
                } else {
                    JSONObject o = new JSONObject(s);
                    n = o.optJSONArray("steps") == null ? 0 : o.getJSONArray("steps").length();
                    name = o.optString("name", "");
                    desc = o.optString("desc", "");
                }
            } catch (Exception ignored) { }
            out.put(new JSONObject().put("id", e.getKey()).put("steps", n).put("name", name).put("desc", desc));
        }
        return new JSONObject().put("scenes", out);
    }

    static JSONObject drop(Context ctx, JSONObject args) throws Exception {
        String id = args.optString("id", "");
        boolean had = scenes(ctx).contains(id);
        if (had) scenes(ctx).edit().remove(id).commit();
        listen(ctx);
        return new JSONObject().put("dropped", had);
    }

    static JSONObject run(Context ctx, JSONObject args) throws Exception {
        return runScene(ctx, args.optString("id", ""));
    }

    private static JSONObject runScene(Context ctx, String id) throws Exception {
        String raw = scenes(ctx).getString(id, null);
        if (raw == null) throw new Exception("noScene");
        return Run.start(ctx, new JSONObject().put("steps", stepsOf(raw)));
    }

    static JSONObject setTrigger(Context ctx, JSONObject args) throws Exception {
        String beacon = beaconId(args.optString("beacon", ""));
        String scene = args.optString("scene", "");
        if (!scenes(ctx).contains(scene)) throw new Exception("noScene");
        if (!triggers(ctx).edit().putString(beacon, scene).commit()) throw new Exception("storeFailed");
        JSONArray missing = sync(ctx);
        return new JSONObject().put("beacon", beacon).put("scene", scene).put("listening", listening).put("missing", missing);
    }

    static JSONObject listTriggers(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(triggers(ctx).getAll()).entrySet()) {
            out.put(new JSONObject().put("beacon", e.getKey()).put("scene", String.valueOf(e.getValue())));
        }
        return new JSONObject().put("triggers", out).put("listening", listening).put("missing", missing(ctx));
    }

    static JSONObject dropTrigger(Context ctx, JSONObject args) throws Exception {
        String beacon = args.optString("beacon", "");
        boolean had = triggers(ctx).contains(beacon);
        if (had) triggers(ctx).edit().remove(beacon).commit();
        sync(ctx);
        return new JSONObject().put("dropped", had).put("listening", listening);
    }

    static boolean armed(Context ctx) {
        return !triggers(ctx).getAll().isEmpty();
    }

    static synchronized JSONArray sync(Context ctx) {
        Context app = ctx.getApplicationContext();
        appCtx = app;
        JSONArray missing = new JSONArray();
        if (!armed(app)) {
            stopScan(app);
            app.stopService(new Intent(app, BeaconService.class));
            return missing;
        }
        if (!BeaconService.running) {
            try {
                Intent i = new Intent(app, BeaconService.class);
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i); else app.startService(i);
            } catch (Exception e) {
                ShellBridge.log("beacon service " + e);
                missing.put("serviceStart");
            }
        }
        listen(app);
        JSONArray rest = missing(app);
        for (int i = 0; i < rest.length(); i++) missing.put(rest.optString(i));
        return missing;
    }

    private static BluetoothAdapter adapter(Context ctx) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm == null ? null : bm.getAdapter();
    }

    private static boolean granted(Context ctx, String perm) {
        return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    static JSONArray missing(Context ctx) {
        JSONArray m = new JSONArray();
        BluetoothAdapter a = adapter(ctx);
        if (a == null || !a.isEnabled()) m.put("bluetoothOff");
        if (Build.VERSION.SDK_INT >= 31) {
            if (!granted(ctx, "android.permission.BLUETOOTH_CONNECT")) m.put("BLUETOOTH_CONNECT");
            if (!granted(ctx, "android.permission.BLUETOOTH_ADVERTISE")) m.put("BLUETOOTH_ADVERTISE");
        }
        return m;
    }

    static synchronized void listen(Context ctx) {
        Context app = ctx.getApplicationContext();
        appCtx = app;
        stopScan(app);
        if (!armed(app) && scenes(app).getAll().isEmpty()) return;
        BluetoothAdapter a = adapter(app);
        if (a == null || !a.isEnabled()) return;
        if (Build.VERSION.SDK_INT >= 31 && (!granted(app, "android.permission.BLUETOOTH_CONNECT")
                || !granted(app, "android.permission.BLUETOOTH_ADVERTISE"))) return;
        BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null) return;
        try {
            BluetoothGattServer s = bm.openGattServer(app, new BluetoothGattServerCallback() {
                @Override
                public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                        BluetoothGattCharacteristic ch, boolean prep, boolean respond, int offset, byte[] value) {
                    if (CHAR_UUID.equals(ch.getUuid())) fire(app, value);
                    else if (RUN_CHAR_UUID.equals(ch.getUuid())) runById(app, value);
                    if (respond) {
                        BluetoothGattServer srv = server;
                        if (srv != null) { try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null); } catch (Exception ignored) { } }
                    }
                }

                @Override
                public void onCharacteristicReadRequest(BluetoothDevice device, int requestId,
                        int offset, BluetoothGattCharacteristic ch) {
                    BluetoothGattServer srv = server;
                    if (srv == null) return;
                    byte[] out = new byte[0];
                    if (LIST_CHAR_UUID.equals(ch.getUuid())) {
                        byte[] data = offset == 0 ? (listBytes = sceneListBytes(app)) : listBytes;
                        int from = Math.min(offset, data.length);
                        out = Arrays.copyOfRange(data, from, data.length);
                    }
                    try { srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, out); } catch (Exception ignored) { }
                }
            });
            if (s == null) return;
            BluetoothGattService svc = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic ch = new BluetoothGattCharacteristic(CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            svc.addCharacteristic(ch);
            BluetoothGattCharacteristic list = new BluetoothGattCharacteristic(LIST_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
            svc.addCharacteristic(list);
            BluetoothGattCharacteristic runCh = new BluetoothGattCharacteristic(RUN_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            svc.addCharacteristic(runCh);
            s.addService(svc);
            server = s;
            BluetoothLeAdvertiser av = a.getBluetoothLeAdvertiser();
            if (av != null) {
                AdvertiseSettings set = new AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                        .setConnectable(true)
                        .setTimeout(0)
                        .build();
                AdvertiseData data = new AdvertiseData.Builder()
                        .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                        .build();
                AdvertiseCallback ac = new AdvertiseCallback() {
                    @Override public void onStartFailure(int code) { ShellBridge.log("trigger adv fail " + code); }
                };
                av.startAdvertising(set, data, ac);
                adv = ac;
            }
            listening = true;
        } catch (Exception e) {
            ShellBridge.log("trigger server " + e);
        }
    }

    static synchronized void stopScan(Context ctx) {
        listening = false;
        BluetoothAdapter a = adapter(ctx.getApplicationContext());
        AdvertiseCallback ac = adv;
        adv = null;
        if (ac != null && a != null && a.getBluetoothLeAdvertiser() != null) {
            try { a.getBluetoothLeAdvertiser().stopAdvertising(ac); } catch (Exception ignored) { }
        }
        BluetoothGattServer s = server;
        server = null;
        if (s != null) { try { s.close(); } catch (Exception ignored) { } }
    }

    private static void fire(Context app, byte[] value) {
        if (app == null || value == null) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length && i < 20; i++) {
            int c = value[i] & 0xFF;
            if (c < 0x21 || c > 0x7E) break;
            sb.append((char) c);
        }
        String id = sb.toString();
        if (id.isEmpty()) return;
        String scene = triggers(app).getString(id, null);
        if (scene == null) return;
        long now = SystemClock.elapsedRealtime();
        Long last = lastRun.get(id);
        if (last != null && now - last < DEBOUNCE_MS) return;
        lastRun.put(id, now);
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "microspec:beacon").acquire(10_000L);
        } catch (Exception ignored) { }
        try { runScene(app, scene); } catch (Exception e) { ShellBridge.log("beacon " + id + " " + e); }
        Events.push("beacon:" + id);
    }

    private static void runById(Context app, byte[] value) {
        if (app == null || value == null) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length && i < 64; i++) {
            int c = value[i] & 0xFF;
            if (c < 0x21 || c > 0x7E) break;
            sb.append((char) c);
        }
        String id = sb.toString();
        if (!id.matches("[A-Za-z0-9._-]{1,64}")) return;
        if (!scenes(app).contains(id)) return;
        long now = SystemClock.elapsedRealtime();
        Long last = lastRun.get(id);
        if (last != null && now - last < DEBOUNCE_MS) return;
        lastRun.put(id, now);
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "microspec:beacon").acquire(10_000L);
        } catch (Exception ignored) { }
        try { runScene(app, id); } catch (Exception e) { ShellBridge.log("run " + id + " " + e); }
        Events.push("scene:" + id);
    }

    private static byte[] sceneListBytes(Context app) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(scenes(app).getAll()).entrySet()) {
            String id = e.getKey();
            String name = id;
            try {
                String s = String.valueOf(e.getValue()).trim();
                if (!s.startsWith("[")) {
                    String nm = new JSONObject(s).optString("name", "");
                    if (!nm.isEmpty()) name = nm;
                }
            } catch (Exception ignored) { }
            sb.append(id).append('\t').append(name).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
