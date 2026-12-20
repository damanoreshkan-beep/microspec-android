package apk.microspec;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

final class Ax56 {

    private static boolean loaded = false;
    private static String loadError = null;

    static {
        try { System.loadLibrary("ax56rf"); loaded = true; }
        catch (Throwable t) { loadError = String.valueOf(t.getMessage()); Log.e("ax56rf", "loadLibrary failed", t); }
    }

    private static native int nativeAttach(int fd, int channel, String fw, String blob, long startByte, String logPath);
    private static native int nativeFrames(byte[] out, int channel, int dwell);
    private static native void nativeDetach();

    private static final int REC = 21;
    private static final int DWELL = 300;
    private static final java.util.Set<Integer> CHANNELS = new java.util.HashSet<>(java.util.Arrays.asList(
        1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13,
        36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144,
        149, 153, 157, 161, 165));

    private static volatile boolean attached = false;
    private static volatile int tuned = 6;
    private static volatile boolean reading = false;
    private static Thread reader = null;

    interface Sink { void ok(JSONObject o); void fail(String code, String detail); }
    interface FrameSink { void frame(JSONObject o); void fail(String code, String detail); }

    static void attach(Context ctx, JSONObject args, final Sink sink) {
        if (!loaded) { sink.fail("unavailable", "native driver not loaded: " + loadError); return; }
        final int channel = args.optInt("channel", 6);
        if (!CHANNELS.contains(channel)) { sink.fail("unsupported", "channel " + channel + " is not in the scan plan"); return; }
        final int fd = Usb.fd();
        if (fd < 0) { sink.fail("unavailable", "adapter not open — usb.open 0b05:1997 first"); return; }
        stopFrames();
        attached = false;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                String fw   = stage(app, "fw_cut2_nic.bin", "ax56_fw.bin");
                String blob = stage(app, "full_ch6_tail.bin", "ax56_6.bin");
                String log  = new File(app.getCacheDir(), "ax56rf.log").getAbsolutePath();
                int rc = nativeAttach(fd, channel, fw, blob, 0L, log);
                if (rc == 0) {
                    attached = true;
                    tuned = channel;
                    sink.ok(new JSONObject().put("attached", true).put("channel", channel));
                }
                else if (rc == -4) sink.fail("failed", "firmware did not boot — cold-replug the adapter and try again");
                else if (rc == -2) sink.fail("failed", "could not wrap the USB fd (rc=" + rc + ")");
                else sink.fail("failed", "bring-up failed (rc=" + rc + ")");
            } catch (Throwable t) {
                sink.fail("failed", String.valueOf(t.getMessage()));
            }
        }, "ax56-attach").start();
    }

    static synchronized void frames(JSONObject args, final FrameSink sink) {
        if (!loaded) { sink.fail("unavailable", "native driver not loaded: " + loadError); return; }
        if (!attached) { sink.fail("unavailable", "adapter not attached — rf.attach first"); return; }
        final int channel = args.optInt("channel", tuned);
        if (!CHANNELS.contains(channel)) { sink.fail("unsupported", "channel " + channel + " is not in the scan plan"); return; }
        stopFrames();
        tuned = channel;
        reading = true;
        reader = new Thread(() -> {
            byte[] buf = new byte[256 * REC];
            while (reading) {
                int n = nativeFrames(buf, channel, DWELL);
                if (n < 0) {
                    reading = false;
                    attached = false;
                    sink.fail("failed", n == -2 ? "adapter gone" : "adapter not attached");
                    return;
                }
                for (int i = 0; i < n && reading; i++) {
                    try { sink.frame(frame(buf, i * REC, channel)); } catch (Exception ignored) { }
                }
            }
        }, "ax56-frames");
        reader.start();
    }

    static synchronized void stopFrames() {
        reading = false;
        Thread t = reader;
        reader = null;
        if (t == null || t == Thread.currentThread()) return;
        try { t.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    static JSONObject detach() throws Exception {
        stopFrames();
        attached = false;
        if (loaded) { try { nativeDetach(); } catch (Throwable ignored) { } }
        return new JSONObject().put("detached", true);
    }

    private static JSONObject frame(byte[] b, int o, int channel) throws Exception {
        JSONObject f = new JSONObject()
            .put("a1", mac(b, o + 3)).put("a2", mac(b, o + 9)).put("a3", mac(b, o + 15))
            .put("type", b[o + 1]).put("subtype", b[o + 2]).put("ch", channel);
        if (b[o] != 127) f.put("rssi", (int) b[o]);
        return f;
    }

    private static String mac(byte[] b, int o) {
        StringBuilder s = new StringBuilder(17);
        for (int i = 0; i < 6; i++) {
            if (i > 0) s.append(':');
            int v = b[o + i] & 0xff;
            s.append(Character.forDigit(v >> 4, 16)).append(Character.forDigit(v & 0xf, 16));
        }
        return s.toString();
    }

    private static String stage(Context ctx, String asset, String outName) throws Exception {
        File out = new File(ctx.getCacheDir(), outName);
        if (out.exists() && out.length() > 0) return out.getAbsolutePath();
        try (InputStream in = ctx.getAssets().open(asset);
             OutputStream os = new FileOutputStream(out)) {
            byte[] b = new byte[65536]; int n;
            while ((n = in.read(b)) > 0) os.write(b, 0, n);
        }
        return out.getAbsolutePath();
    }
}
