const source = new URL("../app/src/full/java/apk/microspec/UsbSession.java", import.meta.url);
const stubs = {
  "android.content.BroadcastReceiver": "abstract class BroadcastReceiver { public abstract void onReceive(Context ctx, Intent i); }",
  "android.content.Context": `class Context {
    public static final String USB_SERVICE = "usb";
    public static final int RECEIVER_NOT_EXPORTED = 4;
    public final android.hardware.usb.UsbManager manager = new android.hardware.usb.UsbManager();
    public Object getSystemService(String key) { return manager; }
    public Context getApplicationContext() { return this; }
    public BroadcastReceiver receiver;
    public void registerReceiver(BroadcastReceiver r, IntentFilter f, int... flags) { receiver = r; }
    public void unregisterReceiver(BroadcastReceiver r) { receiver = null; }
  }`,
  "android.content.Intent": `class Intent {
    public android.hardware.usb.UsbDevice device;
    public android.hardware.usb.UsbDevice getParcelableExtra(String key) { return device; }
  }`,
  "android.content.IntentFilter": "class IntentFilter { public IntentFilter(String action) {} }",
  "android.os.Build": "class Build { public static class VERSION { public static int SDK_INT = 34; } }",
  "android.os.SystemClock": `class SystemClock {
    public static long ms;
    public static long elapsedRealtime() { return ms; }
    public static long elapsedRealtimeNanos() { return ms * 1000000; }
  }`,
  "android.util.Log": "class Log { public static String last; public static void i(String tag, String msg) { last = tag + msg; } }",
  "android.util.Base64": `class Base64 {
    public static final int NO_WRAP = 2;
    public static String encodeToString(byte[] buf, int from, int length, int flags) {
      return java.util.Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(buf, from, from + length));
    }
  }`,
  "android.hardware.usb.UsbConstants": "class UsbConstants { public static final int USB_DIR_IN = 128, USB_ENDPOINT_XFER_BULK = 2; }",
  "android.hardware.usb.UsbEndpoint": "class UsbEndpoint { public int getAddress(){return 129;} public int getDirection(){return 128;} public int getType(){return 2;} }",
  "android.hardware.usb.UsbInterface": `class UsbInterface {
    public int id;
    public int getId() { return id; }
    public int getEndpointCount(){return 1;}
    public UsbEndpoint getEndpoint(int i){return new UsbEndpoint();}
  }`,
  "android.hardware.usb.UsbDevice": `class UsbDevice {
    public int vendor = 0x1d50, product = 0x6089;
    public int getVendorId() { return vendor; }
    public int getProductId() { return product; }
    public String getDeviceName() { return "sample"; }
  }`,
  "android.hardware.usb.UsbManager": `class UsbManager {
    public static final String ACTION_USB_DEVICE_DETACHED = "detach", EXTRA_DEVICE = "device";
    public final java.util.Map<String, UsbDevice> devices = new java.util.HashMap<>();
    public java.util.Map<String, UsbDevice> getDeviceList() { return devices; }
    public boolean granted = true;
    public boolean hasPermission(UsbDevice d) { return granted; }
  }`,
  "android.hardware.usb.UsbDeviceConnection": `abstract class UsbDeviceConnection {
    public abstract int bulkTransfer(UsbEndpoint ep, byte[] buf, int length, int timeout);
    public abstract int controlTransfer(int type, int request, int value, int index, byte[] data, int length, int timeout);
    public void releaseInterface(UsbInterface iface) {}
    public void close() {}
  }`,
  "org.json.JSONObject": `class JSONObject {
    final java.util.Map<String,Object> fields = new java.util.HashMap<>();
    public JSONObject put(String k,Object v) { fields.put(k,v); return this; }
    public Object opt(String k) { return fields.get(k); }
    public int getInt(String k) { return (Integer)fields.get(k); }
    public boolean has(String k) { return fields.containsKey(k); }
    public String optString(String k,String d) { return has(k) ? fields.get(k).toString() : d; }
  }`,
};

const checks = `package apk.microspec;
import android.content.Context;
import android.hardware.usb.*;
import android.os.SystemClock;
import org.json.JSONObject;
import java.util.*;
import java.util.concurrent.*;

class UsbReplies {
    static int released;
    static void close(int session) { released = session; }
}
class Usb {
    interface OpenSink { void ok(JSONObject o); void fail(String code, String detail); }
    static int controls;
    static JSONObject control(UsbDeviceConnection c, JSONObject args) throws Exception {
        controls++;
        if (!args.has("reqType") || ((UsbCheck)c).failMode) throw new Exception("sensitive content");
        if (((UsbCheck)c).closeDuringMode) UsbSession.release();
        return new JSONObject().put("len", 0);
    }
}

public class UsbCheck extends UsbDeviceConnection {
    final Context app = new Context();
    final UsbDevice dev = new UsbDevice();
    final UsbInterface iface = new UsbInterface();
    final CountDownLatch closed = new CountDownLatch(1);
    final List<String> cleanup = new ArrayList<>();
    final Thread main = Thread.currentThread();
    final List<Integer> timeouts = new ArrayList<>();
    final List<String> answers = new ArrayList<>();
    final CountDownLatch secondRead = new CountDownLatch(1);
    final Set<byte[]> buffers = new HashSet<>();
    final int id;
    int failures, cost;
    boolean closeDuringRead, closeDuringMode, failMode, stopFails;
    UsbCheck() {
        app.manager.devices.put(dev.getDeviceName(), dev);
        id = UsbSession.attach(app, dev, this, iface);
    }
    public int controlTransfer(int type, int request, int value, int index, byte[] data, int length, int timeout) {
        if (Thread.currentThread() == main || type != 0x40 || request != 1 || value != 0 || index != 0
                || length != 0 || data != null || timeout <= 0 || timeout > 100) throw new AssertionError("unsafe cleanup");
        cleanup.add("idle");
        if (stopFails) throw new IllegalStateException("disconnected");
        return 0;
    }
    public void releaseInterface(UsbInterface claimed) {
        if (claimed != iface) throw new AssertionError("wrong interface");
        cleanup.add("release");
    }
    public void close() {
        cleanup.add("close");
        closed.countDown();
    }
    void mode(int value) {
        CompletableFuture<String> done = new CompletableFuture<>();
        JSONObject args = new JSONObject().put("reqType", 0x40).put("request", 1)
            .put("value", value).put("index", 0).put("data", "");
        UsbSession.transfer(id, false, args, new Usb.OpenSink() {
            public void ok(JSONObject o) { done.complete("ok"); }
            public void fail(String code, String detail) { done.complete(code); }
        });
        try { check(done.get(3, TimeUnit.SECONDS), failMode ? "failed" : closeDuringMode ? "unavailable" : "ok"); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    void finish(boolean idle) {
        UsbSession.release();
        await(closed);
        UsbSession.release();
        check(UsbReplies.released, id);
        check(cleanup, idle ? Arrays.asList("idle", "release", "close") : Arrays.asList("release", "close"));
    }
    public int bulkTransfer(UsbEndpoint ep, byte[] buf, int length, int timeout) {
        timeouts.add(timeout);
        buffers.add(buf);
        buf[0] = (byte) timeouts.size();
        if (timeouts.size() == 2) secondRead.countDown();
        SystemClock.ms += cost;
        if (closeDuringRead) UsbSession.release();
        return failures-- > 0 ? -1 : 1;
    }
    static void await(CountDownLatch latch) {
        try { if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("timed out"); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }
    void run(int n, boolean bulk) {
        CountDownLatch done = new CountDownLatch(n);
        if (!timeouts.isEmpty()) throw new AssertionError("unrequested read");
        for (int i = 0; i < n; i++) {
            UsbSession.transfer(id, bulk, new JSONObject().put("ep", 129).put("timeout", 100), new Usb.OpenSink() {
                public void ok(JSONObject o) {
                    if (n > 1 && answers.isEmpty()) await(secondRead);
                    answers.add(o.optString("data", ""));
                    done.countDown();
                }
                public void fail(String code, String detail) { answers.add(code); done.countDown(); }
            });
        }
        await(done);
        UsbSession.release();
    }
    static void check(Object got, Object wanted) {
        if (!got.equals(wanted)) throw new AssertionError("expected " + wanted + ", got " + got);
    }
    static void verify() {
        UsbCheck stream = new UsbCheck();
        stream.run(8, true);
        check(stream.answers, Arrays.asList("AQ==","Ag==","Aw==","BA==","BQ==","Bg==","Bw==","CA=="));
        check(stream.buffers.size(), 2);
        check(stream.timeouts.size(), 8);
        check(android.util.Log.last.contains("reads=8 bytes=8"), true);
        UsbCheck retry = new UsbCheck();
        retry.failures = 1; retry.cost = 37; retry.run(1, true);
        check(retry.timeouts, Arrays.asList(100, 63));
        check(retry.answers, Arrays.asList("Ag=="));
        UsbCheck twice = new UsbCheck();
        twice.failures = 2; twice.cost = 2; twice.run(1, true);
        check(twice.timeouts, Arrays.asList(100, 98));
        check(twice.answers, Arrays.asList("failed"));
        UsbCheck exhausted = new UsbCheck();
        exhausted.failures = 1; exhausted.cost = 100; exhausted.run(1, true);
        check(exhausted.timeouts, Arrays.asList(100));
        UsbCheck detached = new UsbCheck();
        detached.app.manager.devices.clear(); detached.failures = 1; detached.run(1, true);
        check(detached.timeouts, Arrays.asList(100));
        UsbCheck closed = new UsbCheck();
        closed.closeDuringRead = true; closed.failures = 1; closed.run(1, true);
        check(closed.timeouts, Arrays.asList(100));
        check(closed.answers, Arrays.asList("unavailable"));
        UsbCheck control = new UsbCheck();
        control.run(1, false);
        check(Usb.controls, 1);
        check(android.util.Log.last.contains("sensitive content"), false);
        check(android.util.Log.last.endsWith("lastError=control"), true);
        UsbCheck orphan = new UsbCheck();
        orphan.mode(1);
        orphan.finish(true);
        UsbCheck failedStart = new UsbCheck();
        failedStart.failMode = true;
        failedStart.mode(1);
        failedStart.finish(false);
        UsbCheck starting = new UsbCheck();
        starting.closeDuringMode = true;
        starting.mode(1);
        starting.finish(true);
        UsbCheck stopping = new UsbCheck();
        stopping.mode(1);
        stopping.mode(0);
        stopping.finish(false);
        UsbCheck inflight = new UsbCheck();
        inflight.mode(1);
        inflight.closeDuringRead = true;
        inflight.run(1, true);
        inflight.finish(true);
        UsbCheck failedStop = new UsbCheck();
        failedStop.mode(1);
        failedStop.stopFails = true;
        failedStop.finish(true);
        UsbCheck other = new UsbCheck();
        other.dev.product++;
        other.mode(1);
        other.finish(false);
        UsbCheck otherInterface = new UsbCheck();
        otherInterface.iface.id++;
        otherInterface.mode(1);
        otherInterface.finish(false);
        UsbCheck unplugged = new UsbCheck();
        unplugged.mode(1);
        android.content.Intent event = new android.content.Intent();
        event.device = unplugged.dev;
        unplugged.app.receiver.onReceive(unplugged.app, event);
        unplugged.finish(false);
        UsbCheck revoked = new UsbCheck();
        revoked.mode(1);
        revoked.app.manager.granted = false;
        revoked.finish(false);
    }
    public static void main(String[] args) {
        try { verify(); System.out.println("USB queue, ordering, buffers, retry budget, RX cleanup, close and log passed"); System.exit(0); }
        catch (Throwable t) { t.printStackTrace(); System.exit(1); }
    }
}`;

const run = async (command, args) => {
  const { success } = await new Deno.Command(command, { args, stdout: "inherit", stderr: "inherit" }).output();
  if (!success) throw new Error(command + " failed");
};
const tmp = await Deno.makeTempDir({ dir: new URL("../", import.meta.url).pathname, prefix: ".usb-check-" });
try {
  const files = [source.pathname, tmp + "/UsbCheck.java"];
  await Deno.writeTextFile(files[1], checks);
  for (const [type, body] of Object.entries(stubs)) {
    const split = type.lastIndexOf(".");
    const path = tmp + "/" + type.slice(split + 1) + ".java";
    await Deno.writeTextFile(path, "package " + type.slice(0, split) + "; public " + body);
    files.push(path);
  }
  await run("javac", ["--release", "8", "-Xlint:-options", "-proc:none", "-d", tmp, ...files]);
  await run("java", ["-cp", tmp, "apk.microspec.UsbCheck"]);
} finally {
  await Deno.remove(tmp, { recursive: true });
}
