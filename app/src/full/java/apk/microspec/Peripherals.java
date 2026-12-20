package apk.microspec;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.bluetooth.BluetoothDevice;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

/**
 * Bluetooth LE and USB — the two the web technically "has" and still cannot do.
 *
 * Web Bluetooth and WebUSB both work through a CHOOSER: the user picks one device and the page gets that
 * one. Neither can enumerate, which is precisely what a scanner needs. Here BLE advertising is a stream
 * of everything in range and USB is a plain list.
 *
 * At targetSdk 31 the MODERN model applies: BLUETOOTH_SCAN to scan and BLUETOOTH_CONNECT to read a
 * device name. The legacy BLUETOOTH/BLUETOOTH_ADMIN pair carries maxSdkVersion=30 and simply does not
 * exist here — checking for it reports a failure nobody can ever fix. Location is still required because
 * we do not declare neverForLocation: a scan reveals where you are.
 */
final class Peripherals {

    private static BluetoothAdapter adapter(Context ctx) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm == null ? null : bm.getAdapter();
    }

    static JSONObject state(Context ctx) throws Exception {
        BluetoothAdapter a = adapter(ctx);
        JSONObject o = new JSONObject()
                .put("supported", a != null)
                .put("on", a != null && a.isEnabled())
                .put("advertising", advertising());
        if (a == null) return o;
        // NOTHING here is defaulted. A controller that cannot do extended advertising answers 0 from
        // getLeMaximumAdvertisingDataLength, and an assumed 1650 is exactly where a payload budget turns
        // into fiction — 31 means legacy only, and no phone owes us more than it says.
        try { o.put("multiAdv", a.isMultipleAdvertisementSupported()); } catch (Exception ignored) { }
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                o.put("extAdv", a.isLeExtendedAdvertisingSupported());
                int max = a.getLeMaximumAdvertisingDataLength();
                if (max > 0) o.put("maxAdvLen", max);
            } catch (Exception ignored) { }
        }
        return o;
    }

    // ---- BLE scanning (a stream, because "what is around me" is never one answer) ----

    interface Sink {
        /** The whole frame, built here. The page cannot classify a tracker from addr/name/rssi: BLE
         *  addresses rotate (DULT requires every 15 min near-owner, every 24 h separated), so identity
         *  lives in the advertisement payload or nowhere. Peripherals owns what a ScanResult means; the
         *  bridge just forwards it. */
        void onDevice(JSONObject frame);
        /** Android reports WHY a scan produced nothing, and throwing that away is how three rounds were
         *  spent guessing. 1 already started · 2 registration failed · 3 internal error · 4 unsupported
         *  · 5 out of hardware resources · 6 scanning too frequently (a ~30s app-wide block). */
        void onFail(int code);
        /** startScan returned without throwing. Until this existed, "no devices" and "never started"
         *  were the same empty screen. */
        void onStarted();
    }

    private static ScanCallback callback;
    private static BroadcastReceiver discovery;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex(byte[] b) {
        if (b == null || b.length == 0) return null;
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    /**
     * Everything a ScanResult knows, as one frame.
     *
     * `raw` is canonical and the rest is convenience: Android's own parser silently drops malformed AD
     * structures, and a reduced schema cannot classify a protocol invented after this was written. An
     * absent field means the device did not advertise it — nothing here defaults, because an assumed
     * transmit power is exactly where an RSSI distance estimate turns into fiction.
     */
    private static JSONObject frame(ScanResult r) throws Exception {
        String name = null;
        try { name = r.getDevice().getName(); } catch (SecurityException ignored) { }
        JSONObject o = new JSONObject()
                .put("addr", r.getDevice().getAddress())
                .put("name", name == null ? "" : name)
                .put("rssi", r.getRssi())
                .put("at", System.currentTimeMillis())
                .put("tns", r.getTimestampNanos());

        android.bluetooth.le.ScanRecord rec = r.getScanRecord();
        if (rec != null) {
            String raw = hex(rec.getBytes());
            if (raw != null) o.put("raw", raw);
            // Integer.MIN_VALUE is the documented "no Tx Power AD structure present" sentinel.
            int adTx = rec.getTxPowerLevel();
            if (adTx != Integer.MIN_VALUE) o.put("tx", adTx);
        }

        if (Build.VERSION.SDK_INT >= 26) {
            // Extended advertising carries its own Tx power; prefer the AD structure when both exist.
            int tx = r.getTxPower();
            if (tx != ScanResult.TX_POWER_NOT_PRESENT && !o.has("tx")) o.put("tx", tx);
            int sid = r.getAdvertisingSid();
            if (sid != ScanResult.SID_NOT_PRESENT) o.put("sid", sid);
            o.put("dstat", r.getDataStatus());
            o.put("legacy", r.isLegacy());
            o.put("conn", r.isConnectable());
        }
        return o;
    }

    /** Location services being OFF returns an empty BLE scan with no error at all — the single most
     *  confusing failure here, since every permission reads as granted. */
    static boolean locationOn(Context ctx) {
        android.location.LocationManager lm = (android.location.LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
            return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) { return false; }
    }

    static void startScan(Context ctx, final Sink sink) throws Exception {
        // Name the missing permission rather than a generic "denied": at 31 there are two that matter and
        // they fail identically from the page's side.
        if (Build.VERSION.SDK_INT >= 31
                && ctx.checkSelfPermission("android.permission.BLUETOOTH_SCAN") != PackageManager.PERMISSION_GRANTED) {
            throw new Exception("denied:BLUETOOTH_SCAN");
        }
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw new Exception("denied:ACCESS_FINE_LOCATION");
        }
        BluetoothAdapter a = adapter(ctx);
        if (a == null || !a.isEnabled()) throw new Exception("unavailable");
        BluetoothLeScanner scanner = a.getBluetoothLeScanner();
        if (scanner == null) throw new Exception("unavailable");

        stopScan(ctx);   // one scan at a time; a second subscribe replaces the first rather than stacking
        callback = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                if (r == null || r.getDevice() == null) return;
                try { sink.onDevice(frame(r)); } catch (Exception ignored) { }
            }
            @Override public void onScanFailed(int code) { sink.onFail(code); }
        };
        ScanSettings settings = new ScanSettings.Builder()
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)   // as in Google's own sample
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)           // a scanner the user is watching
                .build();
        // ONE EMPTY FILTER, not null. An unfiltered scan is documented as not starting on Samsung — which
        // is what this device is — and Nordic ship a whole compat library largely to paper over exactly
        // this class of vendor behaviour. An empty ScanFilter matches everything, so nothing is lost.
        java.util.List<ScanFilter> filters = new java.util.ArrayList<>();
        filters.add(new ScanFilter.Builder().build());

        // A SecurityException here is the platform refusing despite the checks above — surface WHICH call
        // failed instead of collapsing it into the same word as a missing permission.
        try { scanner.startScan(filters, settings, callback); }
        catch (SecurityException e) { throw new Exception("denied:startScan " + e.getMessage()); }
        catch (IllegalStateException e) { throw new Exception("unavailable:adapter " + e.getMessage()); }

        // Classic discovery is NOT started alongside: it occupies the same radio and Android documents that
        // it degrades an in-flight LE scan. Kept as a separate receiver only so a future explicit call can
        // use it — never concurrently with startScan.
        discovery = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null) return;
                short rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                String name = null;
                try { name = d.getName(); } catch (SecurityException ignored) { }
                // Classic discovery carries no advertisement at all — no `raw`, which is the page's signal
                // that this sighting cannot be classified rather than that the device advertised nothing.
                try {
                    sink.onDevice(new JSONObject()
                            .put("addr", d.getAddress())
                            .put("name", name == null ? "" : name)
                            .put("rssi", rssi == Short.MIN_VALUE ? -127 : rssi)
                            .put("at", System.currentTimeMillis()));
                } catch (Exception ignored) { }
            }
        };
        try { ctx.registerReceiver(discovery, new IntentFilter(BluetoothDevice.ACTION_FOUND)); } catch (Exception ignored) { }
        sink.onStarted();   // the one fact nobody could see: whether the scan actually began
    }

    static void stopScan(Context ctx) {
        if (discovery != null) {
            try { ctx.unregisterReceiver(discovery); } catch (Exception ignored) { }
            discovery = null;
        }
        try { BluetoothAdapter a0 = adapter(ctx); if (a0 != null) a0.cancelDiscovery(); } catch (Exception ignored) { }
        if (callback == null) return;
        BluetoothAdapter a = adapter(ctx);
        try { if (a != null && a.getBluetoothLeScanner() != null) a.getBluetoothLeScanner().stopScan(callback); }
        catch (Exception ignored) { }
        callback = null;
    }

    // ---- BLE advertising: the transmitter ---------------------------------
    //
    // The role no browser has ever had. Web Bluetooth is central-only, so a page can listen to a
    // peripheral and can never BE one — two phones running the same page are invisible to each other.
    //
    // Non-connectable is not only the safe choice (nothing can open a session against this device); it is
    // what PAYS for the payload. AOSP charges the 3-byte AD flags structure only when
    // `isConnectable && isDiscoverable` (BluetoothLeAdvertiser.totalBytes), so turning connectable off
    // leaves 31 − 1 length − 1 type − 2 company id = 27 bytes. With flags it would be 24.
    //
    // Two things the caller cannot see and must not be made to guess:
    //   · Android forces legacy advertisements to be scannable (setScannable(true), no way to opt out) and
    //     the scanner withholds the report until the scan response arrives — so `more` is a second 27
    //     bytes we are already paying for whether or not anything is put in it.
    //   · The stack strips TRAILING ZERO BYTES from legacy payloads (AdvertiseDataParser.RemoveTrailingZeros).
    //     A payload that ends in 0x00 arrives shorter than it left. That is the caller's problem to encode
    //     around, and it is documented here because nothing in the API hints at it.

    private static final int COMPANY_ID = 0xFFFF;   // the SIG's internal / interoperability-test space. The
                                                    // shell fixes it: a page must not wear a vendor's id.
    private static final int MAX_PAYLOAD = 27;
    private static final int MAX_MS = 180000;       // AdvertiseSettings.setTimeout THROWS above
                                                    // LIMITED_ADVERTISING_MAX_MILLIS — it does not clamp.

    private static AdvertiseCallback adv;
    private static long advUntil;                   // elapsedRealtime deadline; 0 = until silenced

    interface AdvSink {
        void onStarted(JSONObject o);
        /** code from the closed vocabulary, detail carries WHICH failure — Android's five reasons are the
         *  difference between "your payload is too long" and "this phone cannot transmit at all". */
        void onFail(String code, String detail);
    }

    /** Lazily expiring, because setTimeout stops the RADIO and tells nobody: there is no onTimeout. */
    private static boolean advertising() {
        if (adv == null) return false;
        if (advUntil > 0 && android.os.SystemClock.elapsedRealtime() > advUntil) { adv = null; advUntil = 0; return false; }
        return true;
    }

    private static byte[] unhex(String s, String field) throws Exception {
        if (s == null || s.length() == 0 || (s.length() & 1) != 0) throw new Exception("badArgs:" + field + " not hex");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new Exception("badArgs:" + field + " not hex");
            out[i] = (byte) ((hi << 4) | lo);
        }
        // Rejected HERE with the number in the message, rather than let startAdvertising answer
        // ADVERTISE_FAILED_DATA_TOO_LARGE asynchronously with no idea which of the two payloads was long.
        if (out.length > MAX_PAYLOAD) throw new Exception("badArgs:" + field + " " + out.length + ">" + MAX_PAYLOAD);
        return out;
    }

    /** Like unhex, but WITHOUT the per-field 27-byte cap: advertiseRaw assembles several structures and the
     *  only real limit is their 31-byte legacy TOTAL, which the caller checks after summing them all. */
    private static byte[] unhexRaw(String s, String field) throws Exception {
        if (s == null || (s.length() & 1) != 0) throw new Exception("badArgs:" + field + " not hex");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new Exception("badArgs:" + field + " not hex");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** A 16-bit SIG UUID expanded into the Bluetooth base UUID — what addServiceData wants. */
    private static ParcelUuid uuid16(int id) {
        return ParcelUuid.fromString(String.format("0000%04x-0000-1000-8000-00805F9B34FB", id & 0xFFFF));
    }

    private static String advReason(int code) {
        switch (code) {
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE: return "dataTooLarge";
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS: return "tooManyAdvertisers";
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED: return "alreadyStarted";
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR: return "internalError";
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED: return "featureUnsupported";
            default: return "code" + code;
        }
    }

    static void advertise(Context ctx, JSONObject args, final AdvSink sink) throws Exception {
        // Name the permission rather than a generic denial — BLUETOOTH_ADVERTISE is its own runtime ask at
        // 31+, separate from the SCAN one the receiver needs, and they fail identically from the page.
        if (Build.VERSION.SDK_INT >= 31
                && ctx.checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE") != PackageManager.PERMISSION_GRANTED) {
            throw new Exception("denied:BLUETOOTH_ADVERTISE");
        }
        BluetoothAdapter a = adapter(ctx);
        if (a == null || !a.isEnabled()) throw new Exception("unavailable");
        BluetoothLeAdvertiser tx = a.getBluetoothLeAdvertiser();
        // null is the honest "this controller cannot transmit". It is ALSO what a disabled adapter
        // returns, which is why the isEnabled check has to come first or the diagnosis is wrong.
        if (tx == null) throw new Exception("unavailable:noAdvertiser");

        byte[] data = unhex(args.optString("data", ""), "data");
        String moreHex = args.optString("more", "");
        byte[] more = moreHex.length() == 0 ? null : unhex(moreHex, "more");

        int ms = args.optInt("ms", 0);
        if (ms < 0 || ms > MAX_MS) throw new Exception("badArgs:ms 0.." + MAX_MS);

        boolean replaced = advertising();
        silence(ctx);   // one set at a time, the same way a second subscribe replaces a scan

        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)   // 160 units = 100ms
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout(ms)          // the radio stops itself even if this process stops thinking
                .build();

        AdvertiseData payload = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)      // the name is 2 + its own bytes AND the one field that
                .setIncludeTxPowerLevel(false)    // identifies the owner straight through a MAC rotation
                .addManufacturerData(COMPANY_ID, data)
                .build();
        AdvertiseData resp = more == null ? null : new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(COMPANY_ID, more)
                .build();

        final int bytes = data.length + (more == null ? 0 : more.length);
        final boolean wasReplaced = replaced;
        final int hold = ms;
        adv = new AdvertiseCallback() {
            @Override public void onStartSuccess(AdvertiseSettings s) {
                advUntil = hold > 0 ? android.os.SystemClock.elapsedRealtime() + hold : 0;
                try {
                    sink.onStarted(new JSONObject()
                            .put("advertising", true).put("bytes", bytes).put("replaced", wasReplaced));
                } catch (Exception ignored) { }
            }
            @Override public void onStartFailure(int code) {
                adv = null; advUntil = 0;
                sink.onFail(code == AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED ? "unsupported" : "failed",
                        "advertiseFailed:" + advReason(code));
            }
        };
        try { tx.startAdvertising(settings, payload, resp, adv); }
        catch (SecurityException e) { adv = null; throw new Exception("denied:startAdvertising " + e.getMessage()); }
        catch (IllegalArgumentException e) { adv = null; throw new Exception("badArgs:" + e.getMessage()); }
        catch (IllegalStateException e) { adv = null; throw new Exception("unavailable:adapter " + e.getMessage()); }
    }

    // ---- BLE advertising: the RAW transmitter (its own capability) --------
    //
    // Unlike advertise(), this does NOT force company id 0xFFFF: it assembles the exact AD structures the
    // caller hands it, arbitrary company id (manufacturer data) or 16-bit service UUID. That is deliberately
    // the power the ordinary transmitter withholds — a page must not wear a vendor's id — so it lives under
    // its own capability that exactly one consent-gated app lists. It is the proximity-protocol lab: the
    // bytes to raise an Apple/Fast Pair/Swift Pair/Eddystone popup are built by the page and emitted here.
    //
    // The 31-byte legacy budget is summed across every structure and rejected UP FRONT with the number,
    // rather than let startAdvertising answer DATA_TOO_LARGE asynchronously with no idea which one was long.
    static void advertiseRaw(Context ctx, JSONObject args, final AdvSink sink) throws Exception {
        if (Build.VERSION.SDK_INT >= 31
                && ctx.checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE") != PackageManager.PERMISSION_GRANTED) {
            throw new Exception("denied:BLUETOOTH_ADVERTISE");
        }
        BluetoothAdapter a = adapter(ctx);
        if (a == null || !a.isEnabled()) throw new Exception("unavailable");
        BluetoothLeAdvertiser tx = a.getBluetoothLeAdvertiser();
        if (tx == null) throw new Exception("unavailable:noAdvertiser");

        JSONArray structs = args.optJSONArray("structures");
        if (structs == null || structs.length() == 0) throw new Exception("badArgs:structures empty");
        if (structs.length() > 4) throw new Exception("badArgs:structures " + structs.length() + ">4");

        boolean connectable = args.optBoolean("connectable", false);
        int ms = args.optInt("ms", 0);
        if (ms < 0 || ms > MAX_MS) throw new Exception("badArgs:ms 0.." + MAX_MS);

        AdvertiseData.Builder b = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false);

        // Flags cost 3 bytes only when connectable AND discoverable (AOSP totalBytes); we never set
        // discoverable, but charge the flags whenever connectable so the budget can never under-count.
        int total = connectable ? 3 : 0;
        for (int i = 0; i < structs.length(); i++) {
            JSONObject s = structs.getJSONObject(i);
            String kind = s.optString("kind", "");
            int idv = s.optInt("id", -1);
            if (idv < 0 || idv > 0xFFFF) throw new Exception("badArgs:structures[" + i + "].id");
            byte[] data = unhexRaw(s.optString("data", ""), "structures[" + i + "].data");
            total += 2 + 2 + data.length;   // AD length + AD type, the 2-byte id, then the value
            if ("mfg".equals(kind)) b.addManufacturerData(idv, data);
            else if ("svc".equals(kind)) b.addServiceData(uuid16(idv), data);
            else throw new Exception("badArgs:structures[" + i + "].kind " + kind);
        }
        if (total > 31) throw new Exception("badArgs:assembled " + total + ">31");

        boolean replaced = advertising();
        silence(ctx);   // one set at a time — the same slot the ordinary transmitter uses

        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(connectable)
                .setTimeout(ms)
                .build();
        AdvertiseData payload = b.build();

        final int bytes = total;
        final boolean wasReplaced = replaced;
        final int hold = ms;
        adv = new AdvertiseCallback() {
            @Override public void onStartSuccess(AdvertiseSettings s) {
                advUntil = hold > 0 ? android.os.SystemClock.elapsedRealtime() + hold : 0;
                try {
                    sink.onStarted(new JSONObject()
                            .put("advertising", true).put("bytes", bytes).put("replaced", wasReplaced));
                } catch (Exception ignored) { }
            }
            @Override public void onStartFailure(int code) {
                adv = null; advUntil = 0;
                sink.onFail(code == AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED ? "unsupported" : "failed",
                        "advertiseFailed:" + advReason(code));
            }
        };
        try { tx.startAdvertising(settings, payload, adv); }
        catch (SecurityException e) { adv = null; throw new Exception("denied:startAdvertising " + e.getMessage()); }
        catch (IllegalArgumentException e) { adv = null; throw new Exception("badArgs:" + e.getMessage()); }
        catch (IllegalStateException e) { adv = null; throw new Exception("unavailable:adapter " + e.getMessage()); }
    }

    static JSONObject silence(Context ctx) throws Exception {
        AdvertiseCallback held = adv;
        adv = null; advUntil = 0;
        if (held == null) return new JSONObject().put("advertising", false);
        BluetoothAdapter a = adapter(ctx);
        try {
            BluetoothLeAdvertiser tx = a == null ? null : a.getBluetoothLeAdvertiser();
            if (tx != null) tx.stopAdvertising(held);
        } catch (Exception ignored) { }
        return new JSONObject().put("advertising", false);
    }

    // ---- USB --------------------------------------------------------------

    static JSONObject usb(Context ctx) throws Exception {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) throw new Exception("unavailable");
        JSONArray out = new JSONArray();
        Map<String, UsbDevice> devices = um.getDeviceList();
        if (devices != null) for (UsbDevice d : devices.values()) {
            JSONObject o = new JSONObject()
                    .put("vid", d.getVendorId())
                    .put("pid", d.getProductId())
                    .put("cls", d.getDeviceClass());
            String name = d.getProductName();
            if (name != null) o.put("name", name);
            // getSerialNumber needs an open permission on 29+; absent is absent, never a guess.
            out.put(o);
        }
        return new JSONObject().put("devices", out);
    }
}
