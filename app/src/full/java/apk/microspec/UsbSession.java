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
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class UsbSession extends BroadcastReceiver {
    private static final int HACKRF_VID = 0x1d50, HACKRF_PID = 0x6089;
    private static final int VENDOR_OUT = 0x40, SET_MODE = 1, MODE_OFF = 0, MODE_RX = 1;
    private static final ThreadPoolExecutor IO = worker("ms-usb", 8);
    private static final ThreadPoolExecutor PACK = worker("ms-usb-pack", 2);
    private static final ArrayBlockingQueue<Integer> FREE = new ArrayBlockingQueue<>(2);
    static { FREE.add(0); FREE.add(1); }

    private static ThreadPoolExecutor worker(String name, int capacity) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(capacity), r -> new Thread(r, name));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static int sequence;
    private static volatile UsbSession active;
    private final int id;
    private final Context app;
    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final UsbInterface iface;
    private final byte[][] buffers = new byte[2][];
    private final long started = SystemClock.elapsedRealtime();
    private long reads, bytes, controls, retries;
    private volatile String lastError = "none";
    private boolean running;
    private boolean retiring;
    private boolean hackrfRx;
    private volatile boolean detached;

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
        UsbDevice removed = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (active == this && device.equals(removed)) {
            detached = true;
            lastError = "detached";
            release();
        }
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
        UsbReplies.close(s.id);
        try { s.app.unregisterReceiver(s); } catch (Exception ignored) { }
        synchronized (s) {
            s.retiring = true;
            if (s.running) return;
        }
        if (s.hackrfRx && !s.detached) ForkJoinPool.commonPool().execute(s::dispose);
        else s.dispose();
    }

    private void dispose() {
        try {
            if (hackrfRx && !detached && attached()) {
                UsbSession next = active;
                if (next == null || !device.equals(next.device)) {
                    connection.controlTransfer(VENDOR_OUT, SET_MODE, MODE_OFF, 0, null, 0, 100);
                }
            }
        } catch (Exception ignored) { }
        try { connection.releaseInterface(iface); } catch (Exception ignored) { }
        try { connection.close(); } catch (Exception ignored) { }
        Log.i("msUsb", "close reads=" + reads + " bytes=" + bytes + " controls=" + controls
            + " retries=" + retries + " elapsedMs=" + (SystemClock.elapsedRealtime() - started)
            + " lastError=" + lastError);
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
        catch (RejectedExecutionException e) {
            s.lastError = "queue";
            sink.fail("failed", "usb queue full");
        }
    }

    private void run(boolean bulk, JSONObject args, Usb.OpenSink sink) {
        final int slot;
        try { slot = FREE.take(); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sink.fail("failed", "usb interrupted");
            return;
        }
        Callable<JSONObject> response;
        try { response = issue(bulk, args, slot); }
        catch (Exception e) { response = () -> { throw e; }; }
        final Callable<JSONObject> encode = response;
        PACK.execute(() -> {
            try {
                if (active != this) { sink.fail("unavailable", "stale usb session"); return; }
                JSONObject result = encode.call();
                if (active == this) sink.ok(result);
                else sink.fail("unavailable", "stale usb session");
            } catch (Exception e) { sink.fail("failed", String.valueOf(e.getMessage())); }
            finally { FREE.add(slot); }
        });
    }

    private Callable<JSONObject> issue(boolean bulk, JSONObject args, int slot) throws Exception {
        synchronized (this) {
            if (active != this) throw new IllegalStateException("stale usb session");
            running = true;
        }
        try {
            if (bulk) return read(args, slot);
            JSONObject result = control(args);
            controls++;
            return () -> result;
        } catch (Exception e) {
            if (active == this) lastError = e instanceof IllegalArgumentException ? "arguments" : bulk ? "read" : "control";
            throw e;
        } finally {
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
        JSONObject result = Usb.control(connection, args);
        if (device.getVendorId() == HACKRF_VID && device.getProductId() == HACKRF_PID && iface.getId() == 0
                && args.getInt("reqType") == VENDOR_OUT && args.getInt("request") == SET_MODE) {
            hackrfRx = args.getInt("value") == MODE_RX && args.getInt("index") == 0
                && args.optString("data", "").isEmpty();
        }
        return result;
    }

    private boolean attached() {
        UsbManager manager = (UsbManager) app.getSystemService(Context.USB_SERVICE);
        return manager != null && device.equals(manager.getDeviceList().get(device.getDeviceName())) && manager.hasPermission(device);
    }

    private Callable<JSONObject> read(JSONObject args, int slot) throws Exception {
        int address = number(args, "ep", 128, 255);
        int length = args.has("length") ? number(args, "length", 1, 262144) : 512;
        int timeout = args.has("timeout") ? number(args, "timeout", 1, 1500) : 1000;
        if (args.has("data")) throw new IllegalArgumentException("badArgs:data");
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() != address || ep.getDirection() != UsbConstants.USB_DIR_IN
                    || ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (buffers[slot] == null || buffers[slot].length < length) buffers[slot] = new byte[length];
            byte[] buf = buffers[slot];
            long deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.MILLISECONDS.toNanos(timeout);
            int count = connection.bulkTransfer(ep, buf, length, timeout);
            if (count < 0 && active == this && SystemClock.elapsedRealtimeNanos() < deadline && attached()) {
                int left = (int) TimeUnit.NANOSECONDS.toMillis(deadline - SystemClock.elapsedRealtimeNanos());
                if (left > 0 && active == this) {
                    retries++;
                    count = connection.bulkTransfer(ep, buf, length, left);
                }
            }
            if (count < 0) throw new Exception("failed:bulk " + count);
            reads++;
            bytes += count;
            final int size = count;
            return () -> new JSONObject().put("len", size).put("data", Base64.encodeToString(buf, 0, size, Base64.NO_WRAP));
        }
        throw new IllegalArgumentException("badArgs:bulk IN endpoint");
    }
}
