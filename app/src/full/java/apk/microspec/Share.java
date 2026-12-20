package apk.microspec;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * The `share` capability. Two halves:
 *   · share.target — put THIS app in the system share sheet for chosen kinds (share.target). The sheet
 *     targets are DISABLED activity-aliases baked into every full shell (the manifest cannot be patched per
 *     app), and the page turns its own on; a farm of dozens of APKs must not all answer "share audio".
 *     PackageManager remembers the enabled state across restarts and reboots.
 *   · share.incoming — the bytes another app shared IN (a Telegram voice note is ACTION_SEND, audio/ogg,
 *     EXTRA_STREAM). A share that COLD-STARTS the app is held until the page subscribes, then delivered once.
 *
 * MainActivity is shared by both flavours and cannot reference this class, so the intent capture is routed
 * through ShellBridge.onShareIntent (a no-op in lite), exactly like onPageStarted.
 */
final class Share {

    // alias class name (in the CONSTANT java package) -> the kind it advertises.
    static final String[][] ALIASES = {
        { "apk.microspec.ShareAudio", "audio" },
        { "apk.microspec.ShareImage", "image" },
        { "apk.microspec.ShareVideo", "video" },
        { "apk.microspec.ShareText",  "text"  },
        { "apk.microspec.ShareAny",   "any"   },
    };
    private static final int CAP = 8 * 1024 * 1024;   // one frame carries base64; same cap as files.read

    interface Sink { void onShare(JSONObject frame); }
    static volatile Sink sink = null;
    private static volatile JSONObject pending = null;   // a cold-start share, held until the page subscribes

    /** Enable exactly the aliases whose kind is requested, disable the rest. Returns what is enabled now. */
    static JSONObject setTargets(Context ctx, JSONObject args) throws Exception {
        JSONArray want = args.optJSONArray("kinds");
        java.util.HashSet<String> on = new java.util.HashSet<>();
        if (want != null) for (int i = 0; i < want.length(); i++) on.add(want.getString(i));
        PackageManager pm = ctx.getPackageManager();
        JSONArray now = new JSONArray();
        for (String[] a : ALIASES) {
            boolean enable = on.contains(a[1]);
            pm.setComponentEnabledSetting(new ComponentName(ctx, a[0]),
                enable ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
            if (enable) now.put(a[1]);
        }
        ShellBridge.log("share.target enabled=" + now);
        return new JSONObject().put("kinds", now);
    }

    /** Share OUT — hand a link/text to the system chooser (ACTION_SEND). The WebView has no navigator.share,
     *  so this is the only way the profile's "Поділитися" reaches the real sheet instead of the clipboard.
     *  Text only, no bytes: what a farm app shares is its own URL. Android never reports whether the user
     *  completed the share, so the result says only that the chooser opened. */
    static JSONObject send(Context ctx, JSONObject args) throws Exception {
        String title = args.optString("title", "");
        String url = args.optString("url", "");
        String text = args.optString("text", "");
        // A receiver that reads only EXTRA_TEXT still gets the link: join text and url when both are present.
        String body = text.isEmpty() ? url : (url.isEmpty() ? text : text + "\n" + url);
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, body);
        if (!title.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, title);
        Intent chooser = Intent.createChooser(send, title.isEmpty() ? null : title);
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);   // safe from an Activity, required if ctx ever isn't one
        ctx.startActivity(chooser);
        ShellBridge.log("share.send len=" + body.length());
        return new JSONObject().put("opened", true);
    }

    /** Register the page's subscription and flush the held share, if any. */
    static void subscribe(Sink s) {
        sink = s;
        JSONObject p = pending;
        if (p != null && s != null) { pending = null; s.onShare(p); ShellBridge.log("share.flush pending -> new subscriber"); }
    }

    /** Every ACTION_SEND intent MainActivity sees, cold-start and while running. */
    static void onIntent(Context ctx, Intent intent) {
        // Logged to the bridge ring (os -> logs) so a share that does not arrive can be diagnosed on the
        // device without a cable: which action, whether a stream was present, and where it went.
        ShellBridge.log("share.onIntent action=" + (intent == null ? "null" : intent.getAction()) + " type=" + (intent == null ? "" : intent.getType()));
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        JSONObject frame = build(ctx, intent);
        if (frame == null) { ShellBridge.log("share.build -> null (nothing readable)"); return; }
        Sink s = sink;
        ShellBridge.log("share.frame items=" + frame.optJSONArray("items").length() + " -> " + (s != null ? "live sink + held" : "pending"));
        // ALWAYS hold the frame, even when a sink looks live: the sink can belong to a page whose renderer
        // is already dead or mid-reload (a share into a backgrounded app races the reload), and a frame
        // emitted into that WebView vanishes. The next fresh subscribe collects it; the page discards
        // duplicates by the frame's `at`, so double delivery is harmless and lost delivery is impossible.
        pending = frame;
        if (s != null) s.onShare(frame);
    }

    private static JSONObject build(Context ctx, Intent intent) {
        try {
            JSONObject frame = new JSONObject();
            JSONArray items = new JSONArray();
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                byte[] bytes = read(ctx, uri);   // null = unreadable; a share we cannot open is not a share
                ShellBridge.log("share.read uri=" + uri + " bytes=" + (bytes == null ? "FAILED" : String.valueOf(bytes.length)));
                if (bytes != null) {
                    JSONObject it = new JSONObject();
                    String mime = intent.getType();
                    it.put("mime", mime == null ? "" : mime);
                    it.put("name", nameOf(ctx, uri));
                    if (bytes.length > CAP) { it.put("bytes", bytes.length); it.put("tooLarge", true); }
                    else { it.put("bytes", bytes.length); it.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)); }
                    items.put(it);
                }
            }
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null && text.length() > 0) frame.put("text", text.toString());
            if (items.length() == 0 && !frame.has("text")) return null;
            frame.put("items", items);
            frame.put("at", System.currentTimeMillis());
            return frame;
        } catch (Exception e) { return null; }
    }

    // Read up to CAP+1 bytes: enough to fill a frame, plus one to know it was too large without holding a
    // whole video in memory.
    private static byte[] read(Context ctx, Uri uri) {
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n, total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                buf.write(chunk, 0, n);
                if (total > CAP) break;   // one chunk past the cap is enough to flag tooLarge
            }
            return buf.toByteArray();
        } catch (Exception e) { return null; }
        finally { try { if (in != null) in.close(); } catch (Exception ignored) {} }
    }

    private static String nameOf(Context ctx, Uri uri) {
        try {
            Cursor c = ctx.getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null) try { if (c.moveToFirst()) { String s = c.getString(0); if (s != null && !s.isEmpty()) return s; } } finally { c.close(); }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last == null || last.isEmpty() ? "shared" : last;
    }
}
