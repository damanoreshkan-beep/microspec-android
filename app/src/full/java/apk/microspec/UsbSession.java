package apk.microspec;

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
import android.util.Base64;

import org.json.JSONObject;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class UsbSession extends BroadcastReceiver {
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
        1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), r -> new Thread(r, "ms-usb"));
    static { IO.allowCoreThreadTimeOut(true); }

    private static int sequence;
    private static volatile UsbSession active;
    private final int id;
    private final Context app;
    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final UsbInterface iface;
    private boolean running;
    private boolean retiring;

    private UsbSession(Context ctx, UsbDevice device, UsbDeviceConnection connection, UsbInterface iface) {
        this.app = ctx.getApplicationContext();
        this.device = device;
        this.connection = connection;
        this.iface = iface;
        id = sequence = sequence == Integer.MAX_VALUE ? 1 : sequence + 1;
    }

    static int attach(Context ctx, UsbDevice device, UsbDeviceConnection connection, UsbInterface iface) {
        UsbSession s = new UsbSession(ctx, device, connection, iface);
        IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) s.app.registerReceiver(s, filter, Context.RECEIVER_NOT_EXPORTED);
        else s.app.registerReceiver(s, filter);
        active = s;
        return s.id;
    }

    @Override public void onReceive(Context ctx, Intent intent) {
        UsbDevice detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (active == this && device.equals(detached)) release();
    }

    static boolean matches(int id) {
        UsbSession s = active;
        return s != null && s.id == id;
    }

    static JSONObject close(JSONObject args) throws Exception {
        boolean closed = matches(handle(args));
        if (closed) release();
        return new JSONObject().put("closed", closed);
    }

    static void release() {
        UsbSession s = active;
        if (s == null) return;
        active = null;
        try { s.app.unregisterReceiver(s); } catch (Exception ignored) { }
        synchronized (s) {
            s.retiring = true;
            if (s.running) return;
        }
        s.dispose();
    }

    private void dispose() {
        try { connection.releaseInterface(iface); } catch (Exception ignored) { }
        try { connection.close(); } catch (Exception ignored) { }
    }

    private static int number(JSONObject args, String key, int min, int max) {
        Object value = args.opt(key);
        if (value instanceof Number) {
            Number n = (Number) value;
            int i = n.intValue();
            if (i == n.doubleValue() && i >= min && i <= max) return i;
        }
        throw new IllegalArgumentException("badArgs:" + key);
    }

    static int handle(JSONObject args) { return number(args, "session", 1, Integer.MAX_VALUE); }

    static void transfer(int id, boolean bulk, JSONObject args, Usb.OpenSink sink) {
        UsbSession s = active;
        if (s == null || s.id != id) { sink.fail("unavailable", "stale usb session"); return; }
        try { IO.execute(() -> s.run(bulk, args, sink)); }
        catch (RejectedExecutionException e) { sink.fail("failed", "usb queue full"); }
    }

    private void run(boolean bulk, JSONObject args, Usb.OpenSink sink) {
        synchronized (this) {
            if (active != this) { sink.fail("unavailable", "stale usb session"); return; }
            running = true;
        }
        try {
            JSONObject result = bulk ? read(args) : control(args);
            if (active == this) sink.ok(result);
            else sink.fail("unavailable", "stale usb session");
        } catch (Exception e) { sink.fail("failed", String.valueOf(e.getMessage())); }
        finally {
            boolean close;
            synchronized (this) {
                running = false;
                close = retiring;
            }
            if (close) dispose();
        }
    }

    private JSONObject control(JSONObject args) throws Exception {
        if (args.has("length")) number(args, "length", 0, 65535);
        if (args.optString("data", "").length() > 2 * 65535) throw new IllegalArgumentException("badArgs:data");
        return Usb.control(connection, args);
    }

    private JSONObject read(JSONObject args) throws Exception {
        int address = number(args, "ep", 128, 255);
        int length = args.has("length") ? number(args, "length", 1, 262144) : 512;
        int timeout = args.has("timeout") ? number(args, "timeout", 1, 1500) : 1000;
        if (args.has("data")) throw new IllegalArgumentException("badArgs:data");
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() != address || ep.getDirection() != UsbConstants.USB_DIR_IN
                    || ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            byte[] buf = new byte[length];
            int count = connection.bulkTransfer(ep, buf, length, timeout);
            if (count < 0) throw new Exception("failed:bulk " + count);
            return new JSONObject().put("len", count).put("data", Base64.encodeToString(buf, 0, count, Base64.NO_WRAP));
        }
        throw new IllegalArgumentException("badArgs:bulk IN endpoint");
    }
}
