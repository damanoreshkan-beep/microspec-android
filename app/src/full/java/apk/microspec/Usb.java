package apk.microspec;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * USB host — the driver primitives the web cannot reach. WebUSB does not exist in a WebView, and even in a
 * browser it cannot mode-switch a mass-storage device or claim a vendor interface. Here the shell opens the
 * device with UsbManager and does control/bulk transfers directly, which is exactly what the RTL8852AU
 * (ASUS USB-AX56) driver needs: eject the storage personality (0bda:1a2b) to reveal the Wi-Fi one
 * (0b05:1997), then read registers over vendor control transfers (request 0x05).
 *
 * One open connection at a time — there is one adapter. open() asks the user once (UsbManager.requestPermission
 * is the grant; USB host needs no manifest runtime permission). The proven SCSI eject and register-access
 * bytes come from the userspace driver (github.com/damanoreshkan-beep/rtl8852au-userspace, tool/ax56.ts).
 */
final class Usb {

    private static UsbDeviceConnection conn;
    private static UsbInterface iface;
    private static UsbDevice owner;   // the open device, so close() can release every interface we claimed
    private static final String ACTION_PERM = "apk.microspec.USB_PERMISSION";
    private static int requestNumber;
    private static Grant pending;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex(byte[] b, int n) {
        if (b == null || n <= 0) return "";
        char[] out = new char[n * 2];
        for (int i = 0; i < n; i++) { int v = b[i] & 0xFF; out[i * 2] = HEX[v >>> 4]; out[i * 2 + 1] = HEX[v & 0x0F]; }
        return new String(out);
    }

    private static byte[] unhex(String s) throws Exception {
        if (s == null) return new byte[0];
        if ((s.length() & 1) != 0) throw new Exception("badArgs:data not hex");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16), lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new Exception("badArgs:data not hex");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static UsbManager mgr(Context ctx) throws Exception {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) throw new Exception("unavailable");
        return um;
    }

    private static UsbDevice find(Context ctx, int vid, int pid) throws Exception {
        for (UsbDevice d : mgr(ctx).getDeviceList().values())
            if (d.getVendorId() == vid && d.getProductId() == pid) return d;
        return null;
    }

    interface OpenSink { void ok(JSONObject o); void fail(String code, String detail); }

    private static final class Grant extends BroadcastReceiver {
        final Context app;
        final UsbManager manager;
        final UsbDevice device;
        final int index;
        final boolean scoped;
        final OpenSink sink;
        final String action = ACTION_PERM + "." + (++requestNumber);
        PendingIntent intent;

        Grant(Context ctx, UsbManager manager, UsbDevice device, int index, boolean scoped, OpenSink sink) {
            this.app = ctx.getApplicationContext();
            this.manager = manager;
            this.device = device;
            this.index = index;
            this.scoped = scoped;
            this.sink = sink;
        }

        void request() {
            IntentFilter filter = new IntentFilter(action);
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
            else app.registerReceiver(this, filter);
            int flags = PendingIntent.FLAG_ONE_SHOT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            intent = PendingIntent.getBroadcast(app, 0, new Intent(action).setPackage(app.getPackageName()), flags);
            manager.requestPermission(device, intent);
        }

        void cancel() {
            if (pending == this) pending = null;
            try { app.unregisterReceiver(this); } catch (Exception ignored) { }
            if (intent != null) intent.cancel();
        }

        @Override public void onReceive(Context c, Intent i) {
            if (pending != this || !action.equals(i.getAction())) return;
            cancel();
            UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (!i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || !device.equals(d)) {
                sink.fail("denied", "usb permission");
                return;
            }
            try {
                if (!manager.hasPermission(device)) { sink.fail("denied", "usb permission"); return; }
                doOpen(app, manager, device, index, scoped, sink);
            } catch (Exception e) { sink.fail("failed", String.valueOf(e.getMessage())); }
        }
    }

    static void pageEnded() {
        if (pending != null) pending.cancel();
        UsbSession.release();
    }

    /** Open + claim a device by vid/pid, asking the user once. Async: the permission dialog answers through
     *  a receiver, so the bridge replies from the sink rather than optimistically. */
    static void open(Context ctx, JSONObject args, final OpenSink sink) throws Exception {
        final int vid = args.getInt("vid"), pid = args.getInt("pid");
        final int ifIdx = args.optInt("iface", 0);
        if (args.has("session") && !(args.opt("session") instanceof Boolean)) throw new Exception("badArgs:session");
        final boolean scoped = args.optBoolean("session", false);
        final UsbManager um = mgr(ctx);
        final UsbDevice dev = find(ctx, vid, pid);
        if (dev == null) { sink.fail("unavailable", "no device " + vid + ":" + pid); return; }
        if (pending != null) { sink.fail("failed", "usb permission pending"); return; }
        if (um.hasPermission(dev)) { doOpen(ctx, um, dev, ifIdx, scoped, sink); return; }
        Grant grant = new Grant(ctx, um, dev, ifIdx, scoped, sink);
        pending = grant;
        try { grant.request(); }
        catch (Exception e) { grant.cancel(); throw e; }
    }

    private static void doOpen(Context ctx, UsbManager um, UsbDevice dev, int ifIdx, boolean scoped, OpenSink sink) {
        UsbDeviceConnection c = null;
        try {
            UsbSession.release();
            close();
            c = um.openDevice(dev);
            if (c == null) { sink.fail("failed", "openDevice returned null"); return; }
            if (ifIdx < 0 || ifIdx >= dev.getInterfaceCount()) ifIdx = 0;
            UsbInterface itf = dev.getInterface(ifIdx);
            if (!c.claimInterface(itf, true)) { sink.fail("failed", "claimInterface"); return; }
            JSONObject o = new JSONObject().put("opened", true).put("vid", dev.getVendorId()).put("pid", dev.getProductId());
            String nm = dev.getProductName(); if (nm != null) o.put("name", nm);
            if (scoped) {
                o.put("session", UsbSession.attach(ctx, dev, c, itf));
                c = null;
                sink.ok(o);
                return;
            }
            // Claim EVERY other interface too (force = detach any kernel driver on it). A CDC device such as the
            // CH9102 serial bridge routes its class control requests (SET_LINE_CODING = baud, SET_CONTROL_LINE_STATE
            // = DTR/RTS, which is how esptool resets an ESP32 into the bootloader) to its COMM interface, NOT the
            // data interface. If the kernel cdc_acm still holds that COMM interface those transfers ACK but do
            // nothing — the baud never changes and the reset never fires. The bulk data interface stays `iface`;
            // for a single-interface device (the Wi-Fi adapter) this loop is a no-op.
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                if (i == ifIdx) continue;
                try { c.claimInterface(dev.getInterface(i), true); } catch (Exception ignored) { }
            }
            conn = c; iface = itf; owner = dev;
            c = null;
            sink.ok(o);
        } catch (Exception e) { sink.fail("failed", String.valueOf(e.getMessage())); }
        finally { if (c != null) c.close(); }
    }

    /** A control transfer on the open device. IN (reqType&0x80) returns hex; OUT sends the hex `data`. */
    static JSONObject control(JSONObject args) throws Exception {
        if (conn == null) throw new Exception("unavailable:not open");
        return control(conn, args);
    }

    static JSONObject control(UsbDeviceConnection connection, JSONObject args) throws Exception {
        int reqType = args.getInt("reqType"), request = args.getInt("request"), value = args.getInt("value"), index = args.getInt("index");
        boolean in = (reqType & 0x80) != 0;
        byte[] buf; int len;
        if (in) { len = args.optInt("length", 4); buf = new byte[len]; }
        else { buf = unhex(args.optString("data", "")); len = buf.length; }
        int r = connection.controlTransfer(reqType, request, value, index, buf, len, 1000);
        if (r < 0) throw new Exception("failed:control " + r);
        JSONObject o = new JSONObject().put("len", r);
        if (in) o.put("data", hex(buf, r));
        return o;
    }

    /** A bulk transfer on the open device — OUT sends hex, IN reads up to `length` bytes. */
    static JSONObject bulk(JSONObject args) throws Exception {
        if (conn == null || iface == null) throw new Exception("unavailable:not open");
        int ep = args.getInt("ep");
        boolean in = (ep & 0x80) != 0;
        UsbEndpoint uep = endpoint(ep);
        if (uep == null) throw new Exception("failed:no endpoint " + ep);
        int timeout = args.optInt("timeout", 1000);
        byte[] buf; int len;
        if (in) { len = args.optInt("length", 512); buf = new byte[len]; }
        else { buf = unhex(args.optString("data", "")); len = buf.length; }
        int r = conn.bulkTransfer(uep, buf, len, timeout);
        if (r < 0) throw new Exception("failed:bulk " + r);
        JSONObject o = new JSONObject().put("len", r);
        if (in) o.put("data", hex(buf, r));
        return o;
    }

    private static UsbEndpoint endpoint(int addr) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint e = iface.getEndpoint(i);
            if ((e.getAddress() & 0xFF) == (addr & 0xFF)) return e;
        }
        return null;
    }

    /** SCSI eject (mode-switch) on the OPEN storage device: two Bulk-Only CBWs — PREVENT/ALLOW MEDIUM REMOVAL
     *  then START STOP UNIT with LOEJ. The device then re-enumerates as the Wi-Fi pid; the caller re-opens it. */
    static JSONObject switchMode() throws Exception {
        if (conn == null || iface == null) throw new Exception("unavailable:not open");
        UsbEndpoint out = null, in = null;
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint e = iface.getEndpoint(i);
            if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if ((e.getAddress() & 0x80) != 0) in = e; else out = e;
            }
        }
        if (out == null) throw new Exception("failed:no bulk-out on storage interface");
        String[] msgs = {
            "5553424387654321000000000000061e000000000000000000000000000000",
            "5553424397654321000000000000061b000000020000000000000000000000",
        };
        for (String m : msgs) {
            byte[] cbw = unhex(m);
            int s = conn.bulkTransfer(out, cbw, cbw.length, 1000);
            if (s > 0 && in != null) { byte[] csw = new byte[13]; conn.bulkTransfer(in, csw, 13, 1000); }
        }
        close(); // the device drops off the bus and comes back as 0b05:1997 — the caller opens that pid
        return new JSONObject().put("switched", true);
    }

    /** Execute a flat list of USB primitives natively — control (c), bulk (b), poll-until (p). Returns only
     *  the reads by op index, so a thousands-of-ops bring-up is ONE bridge round-trip, not thousands. */
    static JSONObject batch(JSONObject args) throws Exception {
        if (conn == null) throw new Exception("unavailable:not open");
        JSONArray ops = args.getJSONArray("ops");
        boolean stop = args.optBoolean("stopOnError", false);
        JSONArray reads = new JSONArray();
        int fail = 0;
        for (int i = 0; i < ops.length(); i++) {
            JSONObject o = ops.getJSONObject(i);
            String t = o.optString("t", "c");
            try {
                if ("p".equals(t)) {                                   // poll a register until (v & mask) == want
                    int addr = o.getInt("addr"), mask = o.getInt("mask"), want = o.getInt("want"), tries = o.optInt("tries", 2000);
                    byte[] b = new byte[4]; boolean hit = false;
                    for (int k = 0; k < tries; k++) {
                        int r = conn.controlTransfer(0xC0, 0x05, addr & 0xFFFF, (addr >>> 16) & 0xFF, b, 4, 1000);
                        if (r >= 4) { int v = (b[0] & 0xFF) | ((b[1] & 0xFF) << 8) | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 24);
                            if ((v & mask) == (want & mask)) { hit = true; break; } }
                    }
                    if (!hit) { fail++; if (stop) break; }
                } else if ("b".equals(t)) {                            // bulk in/out
                    int ep = o.getInt("ep"); UsbEndpoint uep = endpoint(ep);
                    if (uep == null) { fail++; if (stop) break; else continue; }
                    int to = o.optInt("to", 1000);
                    if ((ep & 0x80) != 0) { int len = o.optInt("len", 512); byte[] buf = new byte[len];
                        int r = conn.bulkTransfer(uep, buf, len, to);
                        if (r < 0) { fail++; if (stop) break; } else reads.put(new JSONObject().put("i", i).put("data", hex(buf, r))); }
                    else { byte[] buf = unhex(o.optString("data", ""));
                        int r = conn.bulkTransfer(uep, buf, buf.length, to);
                        if (r < 0) { fail++; if (stop) break; } }
                } else {                                               // control in/out
                    int rt = o.getInt("rt"), req = o.getInt("req"), val = o.getInt("val"), idx = o.getInt("idx");
                    if ((rt & 0x80) != 0) { int len = o.optInt("len", 4); byte[] buf = new byte[len];
                        int r = conn.controlTransfer(rt, req, val, idx, buf, len, 1000);
                        if (r < 0) { fail++; if (stop) break; } else reads.put(new JSONObject().put("i", i).put("data", hex(buf, r))); }
                    else { byte[] buf = unhex(o.optString("data", ""));
                        int r = conn.controlTransfer(rt, req, val, idx, buf, buf.length, 1000);
                        if (r < 0) { fail++; if (stop) break; } }
                }
            } catch (Exception e) { fail++; if (stop) break; }
        }
        return new JSONObject().put("count", ops.length()).put("fail", fail).put("reads", reads);
    }

    /** The open device's underlying file descriptor, for a native driver (libusb) that wraps it via
     *  libusb_wrap_sys_device. -1 when nothing is open. The interface stays claimed by this conn, so the
     *  native side re-claims the SAME fd idempotently (no EBUSY) and usb.bulk keeps working alongside it. */
    static int fd() { return conn == null ? -1 : conn.getFileDescriptor(); }

    static void close() {
        if (conn == null) return;
        Ax56.stopFrames();
        if (owner != null) {   // release every interface we claimed, not only the data one
            for (int i = 0; i < owner.getInterfaceCount(); i++) {
                try { conn.releaseInterface(owner.getInterface(i)); } catch (Exception ignored) { }
            }
        } else {
            try { if (iface != null) conn.releaseInterface(iface); } catch (Exception ignored) { }
        }
        try { conn.close(); } catch (Exception ignored) { }
        conn = null; iface = null; owner = null;
    }
}
