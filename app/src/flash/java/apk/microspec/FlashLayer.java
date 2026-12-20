package apk.microspec;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import com.crescenzi.esp32.firmware.EspCallback;
import com.crescenzi.esp32.firmware.EspRepo;
import com.crescenzi.esp32.params.BaudRateFormat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import kotlin.jvm.functions.Function0;

/**
 * The `flash` flavour: write firmware to an ESP32 over USB-OTG, natively.
 *
 * WHY NATIVE. The ESP ROM loader is a chatty, timing-tight protocol (SLIP frames, a ~100 ms sync window,
 * thousands of blocks). Driving it from the page means one bridge round-trip per read — measured on
 * 2026-09-16, that cannot meet the sync window, and a 2.7 MB image would be ~42k crossings. So the protocol
 * lives here, next to the USB, and the page makes ONE call and listens for progress.
 *
 * NOTHING HERE IMPLEMENTS THE PROTOCOL. It is EspToolbox's module (MIT, vendored verbatim in
 * src/flash/java/com/crescenzi/esp32) doing the work; this file only wires it up: pick the device, reset it
 * into the download ROM with the line dance that is proven on this hardware, then sync -> init -> write.
 */
final class FlashLayer {
    static final boolean PRESENT = true;

    /** Progress frames out to the page (ShellBridge emits them as `flash.progress`). */
    interface Ev { void on(JSONObject frame); }
    static Ev progress;

    /** The reply channel: the work blocks for minutes, so it never answers inline. */
    interface Sink { void done(boolean ok, JSONObject value, String code, String detail); }

    private static final int CH9102_VID = 0x1a86, CH9102_PID = 0x55d4;

    /**
     * flash.run {url, address?, vid?, pid?} — fetch the image and write it. Runs on its own thread and
     * answers through `sink`; `dispatch` is on the UI thread and must not block.
     */
    static void run(final Context ctx, final JSONObject args, final Sink sink) {
        new Thread(() -> {
            try {
                final int vid = args.optInt("vid", CH9102_VID), pid = args.optInt("pid", CH9102_PID);
                final int address = args.optInt("address", 0);
                final String url = args.getString("url");

                note("fetch", 0);
                byte[] fw = download(url);
                note("fetched " + fw.length + " bytes", 0);

                UsbDevice dev = find(ctx, vid, pid);
                if (dev == null) { sink.done(false, null, "unavailable", "no device " + vid + ":" + pid); return; }

                // The ORDER is EspToolbox's own (USBFlashViewModel.flash): sync FIRST, and only then the baud
                // change, the SPI attach and the write. It deliberately does NOT reset before syncing — its
                // reset is a separate button — because opening the port already disturbs the lines.
                final StringBuilder lastLine = new StringBuilder("?");
                EspRepo esp = new EspRepo(ctx);
                esp.setEspCallback(new EspCallback() {
                    @Override public void onInfo(String line) {
                        lastLine.setLength(0); lastLine.append(line);
                        note(line, -1);
                    }
                    @Override public void onFlashLoading(int percentage) { note(null, percentage); }
                    @Override public void onError(Throwable e) { note("error: " + e.getMessage(), -1); }
                });
                esp.setBaudRateCallback(new Function0<BaudRateFormat>() {
                    @Override public BaudRateFormat invoke() { return BaudRateFormat.B115200; }
                });

                // Which DTR/RTS dance enters the download ROM is board-specific, so sweep the candidates on the
                // port we sync on and keep the first that answers. [dtr1, rts1, dtr2, rts2]; null = no reset,
                // which is their stock behaviour and is right when the board is already in bootloader mode.
                boolean[][] SEQS = {
                    null,                                        // already in the ROM (their stock path)
                    { false, true, true, false },                // DTR=EN, RTS=GPIO0 (their Reset button)
                    { true, false, false, true },                //   swapped
                    { true, true, false, false },
                    { false, false, true, true },
                };
                boolean synced = false;
                for (int i = 0; i < SEQS.length && !synced; i++) {
                    esp.setBootSeq(SEQS[i]);
                    note("sync try " + i, 0);
                    try { synced = esp.chipValidation(); } catch (Exception e) { note("try " + i + ": " + e.getMessage(), -1); }
                    note("try " + i + (synced ? " HIT" : " miss"), -1);
                }
                if (!synced) { sink.done(false, null, "failed", "sync: " + lastLine); return; }

                note("attach", 0);
                esp.changeBaudRate();   // MISSING BEFORE — their flow changes baud between sync and init
                esp.init();
                note("write", 0);
                esp.flashFirmware(fw, address);
                note("done", 100);
                sink.done(true, new JSONObject().put("ok", true).put("bytes", fw.length), null, null);
            } catch (Exception e) {
                sink.done(false, null, "failed", String.valueOf(e.getMessage()));
            }
        }, "ms-flash").start();
    }

    /** One progress frame: a log line, a percentage, or both. */
    private static void note(String line, int pct) {
        Ev ev = progress;
        if (ev == null) return;
        try {
            JSONObject o = new JSONObject();
            if (line != null) o.put("line", line);
            if (pct >= 0) o.put("pct", pct);
            ev.on(o);
        } catch (Exception ignored) { }
    }

    private static UsbDevice find(Context ctx, int vid, int pid) {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) return null;
        for (UsbDevice d : um.getDeviceList().values())
            if (d.getVendorId() == vid && d.getProductId() == pid) return d;
        return null;
    }

    private static byte[] download(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("firmware " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }
}
