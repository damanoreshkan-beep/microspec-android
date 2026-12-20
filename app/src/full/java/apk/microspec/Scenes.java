package apk.microspec;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

final class Scenes {
    private Scenes() {}

    static final int COMPANY = 0xFFFF;
    private static final long DEBOUNCE_MS = 3000;

    private static volatile ScanCallback callback;
    private static volatile boolean listening;
    private static volatile Context appCtx;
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
        if (!b.matches("[!-~]{1,8}")) throw new Exception("badBeacon");
        return b;
    }

    static JSONObject save(Context ctx, JSONObject args) throws Exception {
        String id = sceneId(args);
        JSONArray steps = args.optJSONArray("steps");
        if (steps == null || steps.length() == 0) throw new Exception("noSteps");
        if (!scenes(ctx).edit().putString(id, steps.toString()).commit()) throw new Exception("storeFailed");
        return new JSONObject().put("id", id).put("steps", steps.length());
    }

    static JSONObject list(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(scenes(ctx).getAll()).entrySet()) {
            int n = 0;
            try { n = new JSONArray(String.valueOf(e.getValue())).length(); } catch (Exception ignored) { }
            out.put(new JSONObject().put("id", e.getKey()).put("steps", n));
        }
        return new JSONObject().put("scenes", out);
    }

    static JSONObject drop(Context ctx, JSONObject args) throws Exception {
        String id = args.optString("id", "");
        boolean had = scenes(ctx).contains(id);
        if (had) scenes(ctx).edit().remove(id).commit();
        return new JSONObject().put("dropped", had);
    }

    static JSONObject run(Context ctx, JSONObject args) throws Exception {
        return runScene(ctx, args.optString("id", ""));
    }

    private static JSONObject runScene(Context ctx, String id) throws Exception {
        String raw = scenes(ctx).getString(id, null);
        if (raw == null) throw new Exception("noScene");
        return Run.start(ctx, new JSONObject().put("steps", new JSONArray(raw)));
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
        if (!Peripherals.locationOn(ctx)) m.put("locationOff");
        if (Build.VERSION.SDK_INT >= 31 && !granted(ctx, "android.permission.BLUETOOTH_SCAN")) m.put("BLUETOOTH_SCAN");
        if (!granted(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION)) m.put("ACCESS_FINE_LOCATION");
        if (Build.VERSION.SDK_INT >= 29 && !granted(ctx, "android.permission.ACCESS_BACKGROUND_LOCATION")) m.put("ACCESS_BACKGROUND_LOCATION");
        return m;
    }

    static synchronized void listen(Context ctx) {
        Context app = ctx.getApplicationContext();
        appCtx = app;
        stopScan(app);
        if (!armed(app)) return;
        if (Build.VERSION.SDK_INT >= 31 && !granted(app, "android.permission.BLUETOOTH_SCAN")) return;
        BluetoothAdapter a = adapter(app);
        if (a == null || !a.isEnabled()) return;
        BluetoothLeScanner scanner = a.getBluetoothLeScanner();
        if (scanner == null) return;
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) { heard(r); }
            @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) heard(r); }
            @Override public void onScanFailed(int code) {
                ShellBridge.log("beacon scan failed " + code);
                if (callback == this) listening = false;
            }
        };
        List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder()
                .setManufacturerData(COMPANY, new byte[]{ 'M', 'S' }, new byte[]{ (byte) 0xFF, (byte) 0xFF })
                .build());
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build();
        try {
            scanner.startScan(filters, settings, cb);
            callback = cb;
            listening = true;
        } catch (Exception e) {
            ShellBridge.log("beacon scan " + e);
        }
    }

    static synchronized void stopScan(Context ctx) {
        ScanCallback cb = callback;
        callback = null;
        listening = false;
        if (cb == null) return;
        try {
            BluetoothAdapter a = adapter(ctx.getApplicationContext());
            if (a != null && a.getBluetoothLeScanner() != null) a.getBluetoothLeScanner().stopScan(cb);
        } catch (Exception ignored) { }
    }

    static String parse(ScanRecord rec) {
        if (rec == null) return null;
        byte[] d = rec.getManufacturerSpecificData(COMPANY);
        if (d == null || d.length < 3 || d.length > 10 || d[0] != 'M' || d[1] != 'S') return null;
        for (int i = 2; i < d.length; i++) if (d[i] < 0x21 || d[i] > 0x7E) return null;
        return new String(d, 2, d.length - 2, StandardCharsets.US_ASCII);
    }

    private static void heard(ScanResult r) {
        Context app = appCtx;
        if (r == null || app == null) return;
        String id = parse(r.getScanRecord());
        if (id == null) return;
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
}
