package apk.microspec;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * RTL8852AU (ASUS USB-AX56) native bring-up — the one piece the pure-Java Usb bridge cannot do. The monitor
 * calibration (IQK/TSSI/DPK) is adaptive (read register, compute, write) so it cannot be a static usb.batch
 * op list; it runs in libax56rf.so, the PROVEN userspace driver (rtl8852au-userspace tool/hwdriver.c) wrapped
 * over the same fd Usb already opened. Attach is the ONLY native step: TX (EP5) and RX (EP0x84) stay on
 * Usb.bulk, so the native surface is one call. libusb re-claims the SAME fd idempotently (no EBUSY) and only
 * transfers synchronously, so it never races Usb.bulk.
 *
 * COLD chip only: a warm chip has degraded RX (analog front-end, not software-fixable). nativeAttach returns
 * -4 when the firmware does not boot (STS!=7 — a dirty chip); the app surfaces "replug" then.
 *
 * The firmware + the captured monitor-config tail ride as gzipped assets (private full-flavor only, never the
 * public farm); we gunzip them to the cache once and hand the paths to native.
 */
final class Ax56 {

    private static boolean loaded = false;
    private static String loadError = null;

    static {
        try { System.loadLibrary("ax56rf"); loaded = true; }
        catch (Throwable t) { loadError = String.valueOf(t.getMessage()); Log.e("ax56rf", "loadLibrary failed", t); }
    }

    // fd from Usb's UsbDeviceConnection; channel is informational (only the bundled ch6 blob is shipped);
    // fw/blob are cache paths; startByte is where in the blob the replay begins (0 for the standalone tail);
    // logPath receives the driver's step log for the app's Log tab. Returns 0 ok, negative on failure.
    private static native int nativeAttach(int fd, int channel, String fw, String blob, long startByte, String logPath, int cal);
    private static native void nativeDetach();

    // Per-channel bring-up: each channel ships its own captured monitor blob, and only 2.4 GHz ch6 runs the
    // (2.4-tuned) live TX calibration — 5 GHz stays replay-only, which is RX/monitor-capable. { asset, cal }.
    private static final java.util.Set<Integer> CHANNELS = new java.util.HashSet<>(java.util.Arrays.asList(
        1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13,      // 2.4 GHz (all)
        36, 40, 44, 48, 149, 153, 157, 161, 165));      // 5 GHz (non-DFS: UNII-1 + UNII-3)
    private static String[] blobFor(int ch) {
        if (!CHANNELS.contains(ch)) return null;
        // 2.4 GHz runs the (2.4-tuned) live TX calibration; 5 GHz is replay-only (RX/monitor-capable).
        return new String[]{ "full_ch" + ch + "_tail.bin", ch <= 14 ? "1" : "0" };
    }

    interface Sink { void ok(JSONObject o); void fail(String code, String detail); }

    /** Bring the already-open adapter on air. Async: the native bring-up takes seconds (fwdl + replay + cal),
     *  far too long for the bridge's UI thread, so it runs on a worker and answers through the sink. */
    static void attach(Context ctx, JSONObject args, final Sink sink) {
        if (!loaded) { sink.fail("unavailable", "native driver not loaded: " + loadError); return; }
        final int channel = args.optInt("channel", 6);
        final String[] pick = blobFor(channel);
        if (pick == null) { sink.fail("unsupported", "channel " + channel + " has no bring-up blob in this build"); return; }
        final int fd = Usb.fd();
        if (fd < 0) { sink.fail("unavailable", "adapter not open — usb.open 0b05:1997 first"); return; }
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                String fw   = stage(app, "fw_cut2_nic.bin", "ax56_fw.bin");
                String blob = stage(app, pick[0], "ax56_" + channel + ".bin");
                String log  = new File(app.getCacheDir(), "ax56rf.log").getAbsolutePath();
                int rc = nativeAttach(fd, channel, fw, blob, 0L, log, Integer.parseInt(pick[1]));
                if (rc == 0) sink.ok(new JSONObject().put("attached", true).put("channel", channel));
                else if (rc == -4) sink.fail("failed", "firmware did not boot — cold-replug the adapter and try again");
                else if (rc == -2) sink.fail("failed", "could not wrap the USB fd (rc=" + rc + ")");
                else sink.fail("failed", "bring-up failed (rc=" + rc + ")");
            } catch (Throwable t) {
                sink.fail("failed", String.valueOf(t.getMessage()));
            }
        }, "ax56-attach").start();
    }

    static JSONObject detach() throws Exception {
        if (loaded) { try { nativeDetach(); } catch (Throwable ignored) { } }
        return new JSONObject().put("detached", true);
    }

    // Copy a bundled asset to the cache directory once (reused if already staged), returning its path. The
    // assets are shipped .gz but aapt decompresses them into the APK as plain .bin, so this is a plain copy;
    // AssetManager streams them out (AGP still DEFLATE-packs them, so the APK stays small).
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
