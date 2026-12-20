package apk.microspec;

import android.app.Activity;
import android.content.Intent;
import android.util.Base64;
import android.view.View;
import android.widget.FrameLayout;

import org.godotengine.godot.Godot;
import org.godotengine.godot.GodotHost;
import org.godotengine.godot.plugin.GodotPlugin;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * The Godot engine UNDER the page (the `godot` flavour, 2026-09-05). Godot runs as a library — one instance per
 * process, driven by hand the way GodotFragment drives it (initEngine → onInitRenderView → the lifecycle) but
 * without a FragmentActivity: MainActivity stays a framework Activity shared with lite and full, and this host
 * owns the engine's view, placed FIRST in the root FrameLayout so the transparent WebView draws over it.
 *
 * A project arrives as a .pck from the page's OWN origin (checked against the bridge's allowed origin — the
 * same lock every action has), cached under files/godot by the URL's digest, and loaded with --main-pack.
 * The engine cannot swap a main pack once up, so a start with a different pack after the first answers
 * `unavailable`; the project itself can load further packs (ProjectSettings.load_resource_pack) if it wants.
 *
 * Permissions: Godot's CameraServer asks for CAMERA through the host activity; MainActivity forwards the
 * result here so the engine's own PermissionsUtil sees it. Nothing else is declared for this flavour — the
 * manifest is `full`'s, and CAMERA is already in it.
 */
final class GodotLayer implements GodotHost {
    static final boolean PRESENT = true;

    interface StateSink { void onState(JSONObject frame); }
    static StateSink sink;

    private static GodotLayer inst;
    private final MainActivity activity;
    private final FrameLayout root;
    private Godot godot;
    private FrameLayout view;
    private MsPortalPlugin plugin;
    private String packPath;
    private String state = "stopped";
    private JSONObject pendingParams;

    private GodotLayer(MainActivity a, FrameLayout r) { activity = a; root = r; }

    static void attach(MainActivity activity, FrameLayout root) { inst = new GodotLayer(activity, root); }

    // ---- lifecycle, forwarded by MainActivity ------------------------------------------------------

    static void onStart() { if (inst != null && inst.view != null) inst.godot.onStart(inst); }
    static void onResume() { if (inst != null && inst.view != null) inst.godot.onResume(inst); }
    static void onPause() { if (inst != null && inst.view != null) inst.godot.onPause(inst); }
    static void onStop() { if (inst != null && inst.view != null) inst.godot.onStop(inst); }
    /** The library allows ONE engine per process: a second initEngine after the Activity is destroyed fails with
     *  "Unable to setup the Godot engine" (the S25, 2026-09-06). Godot's own activity ends the process on
     *  destroy for the same reason — so does this layer once an engine ran; the next tap starts a fresh one. */
    static void onDestroy() {
        if (inst == null || inst.view == null) return;
        try { inst.godot.onDestroy(inst); } catch (Exception ignored) { }
        inst.view = null;
        log("destroyed — the process ends with the engine");
        android.os.Process.killProcess(android.os.Process.myPid());
    }
    /** The engine sees Back only while it runs; the page keeps its own history either way. */
    static boolean onBackPressed() { if (inst != null && inst.view != null && "running".equals(inst.state)) inst.godot.onBackPressed(); return false; }
    static void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (inst != null && inst.godot != null) { try { inst.godot.onRequestPermissionsResult(code, permissions, results); } catch (Exception ignored) { } }
    }
    static void onActivityResult(int code, int resultCode, Intent data) {
        if (inst != null && inst.godot != null) { try { inst.godot.onActivityResult(code, resultCode, data); } catch (Exception ignored) { } }
    }

    // ---- the bridge's actions ----------------------------------------------------------------------

    /** godot.start {pack, params?} — fetch (or take the cached) pack, then bring the engine up under the page. */
    static JSONObject start(JSONObject args, String allowedOrigin) throws Exception {
        if (inst == null) throw new Exception("unavailable");
        String pack = args.optString("pack", "");
        if (!pack.startsWith("https://") || allowedOrigin == null || allowedOrigin.isEmpty() || !pack.startsWith(allowedOrigin + "/")) throw new Exception("denied");
        inst.pendingParams = args.optJSONObject("params");
        if (inst.view != null) {
            // one engine per process: the same pack is a no-op start, another pack cannot be swapped live
            if (!pack.equals(inst.packUrl)) throw new Exception("unavailable");
            inst.view.setVisibility(View.VISIBLE);
            inst.godot.onResume(inst);
            inst.pushParams();
            return new JSONObject().put("state", inst.state).put("engine", ENGINE).put("cached", true);
        }
        inst.setState("loading", null);
        final File dir = new File(inst.activity.getFilesDir(), "godot");
        dir.mkdirs();
        final File file = new File(dir, sha8(pack) + ".pck");
        final boolean cached = file.length() > 0;
        inst.packUrl = pack;
        log("start pack=" + pack + " cached=" + cached);
        new Thread(() -> {
            try {
                // the cached pack is VALIDATED every start (a conditional GET: 304 keeps it, 200 replaces it) —
                // the project ships with the web and must update like the web, never freeze under one URL
                boolean fresh = download(pack, file);
                log("pack " + (fresh ? "fetched" : "unchanged") + " " + file.length() + " bytes");
                inst.packPath = file.getAbsolutePath();
                inst.activity.runOnUiThread(() -> {
                    try { inst.bringUp(); }
                    catch (Throwable e) { log("bringUp threw " + e); inst.setState("failed", "engine: " + e.getMessage()); }
                });
            } catch (Exception e) {
                log("pack failed " + e);
                file.delete();
                inst.setState("failed", "pack: " + e.getMessage());
            }
        }, "godot-pack").start();
        return new JSONObject().put("state", "starting").put("engine", ENGINE).put("cached", cached);
    }

    /** godot.stop — the project releases the camera on its `stop` signal; the view hides, the engine pauses. */
    static JSONObject stop() throws Exception {
        if (inst == null || inst.view == null) throw new Exception("unavailable");
        if (inst.plugin != null) inst.plugin.stop();
        inst.view.setVisibility(View.GONE);
        inst.godot.onPause(inst);
        inst.setState("stopped", null);
        return new JSONObject().put("state", "stopped");
    }

    /** A value as JSON text — the project parses it with JSON.parse_string, so a string must carry its quotes
     *  (a bare `environment` reached the parser once: "Expected 'true', 'false', or 'null'"). */
    private static String jsonOf(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        if (v instanceof String) return JSONObject.quote((String) v);
        return String.valueOf(v);   // numbers, booleans, JSONObject, JSONArray all print as JSON
    }

    static JSONObject set(JSONObject args) throws Exception {
        if (inst == null || inst.plugin == null) throw new Exception("unavailable");
        inst.plugin.set(args.getString("key"), jsonOf(args.opt("value")));
        return new JSONObject().put("ok", true);
    }

    static JSONObject input(JSONObject args) throws Exception {
        if (inst == null || inst.plugin == null) throw new Exception("unavailable");
        inst.plugin.input(args.toString());
        return new JSONObject().put("ok", true);
    }

    static JSONObject save(JSONObject args) throws Exception {
        if (inst == null || inst.plugin == null) throw new Exception("unavailable");
        String name = args.optString("name", "");
        if (name.isEmpty()) name = "portal-" + System.currentTimeMillis() + ".png";
        inst.plugin.save(name);
        // the bytes come back through MsPortal.saved(name, base64) when the project has rendered the frame
        return new JSONObject().put("name", name).put("bytes", 0);
    }

    // ---- the project's answers -----------------------------------------------------------------------

    static void onProjectState(String json) {
        if (inst == null) return;
        try {
            JSONObject o = new JSONObject(json);
            if (o.has("state")) inst.state = o.getString("state");
            if (!"running".equals(o.optString("state")) || o.has("detail")) log("project " + json);   // the fps beat stays quiet
            emit(o);
        } catch (Exception e) { log("project state unreadable: " + json); }
    }

    static void onProjectSavedFile(String name, String path) {
        if (inst == null) return;
        File f = new File(path);
        log("saved file " + path + " " + f.length() + " bytes");
        try { inst.activity.saveFile(name, "image/png", f); f.delete(); }
        catch (Exception e) { inst.setState(inst.state, "save: " + e.getMessage()); }
    }

    static void onProjectSaved(String name, String base64) {
        if (inst == null) return;
        try {
            byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
            inst.activity.saveBytes(name, "image/png", bytes);
        } catch (Exception e) {
            inst.setState(inst.state, "save: " + e.getMessage());
        }
    }

    // ---- the engine ------------------------------------------------------------------------------------

    private static final String ENGINE = "4.7.2.stable";
    private String packUrl;

    /** Every step into the shell's log ring (system.logs) — the one channel that survives a crash of the next step. */
    private static void log(String line) { ShellBridge.log("godot: " + line); }

    private void bringUp() throws Exception {
        setState("starting", null);
        log("bringUp pack=" + packPath + " (" + new File(packPath).length() + " bytes)");
        godot = Godot.getInstance(activity);
        plugin = new MsPortalPlugin(godot);
        log("initEngine…");
        if (!godot.initEngine(this, getCommandLine(), getHostPlugins(godot))) throw new Exception("initEngine returned false");
        log("initEngine ok, renderer view…");
        view = godot.onInitRenderView(this);
        if (view == null) throw new Exception("render view");
        root.addView(view, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        log("view added, start+resume");
        godot.onStart(this);
        godot.onResume(this);
        log("engine up");
    }

    private void pushParams() {
        if (pendingParams == null || plugin == null) return;
        java.util.Iterator<String> it = pendingParams.keys();
        while (it.hasNext()) { String k = it.next(); plugin.set(k, jsonOf(pendingParams.opt(k))); }
        pendingParams = null;
    }

    private void setState(String s, String detail) {
        state = s;
        try {
            JSONObject o = new JSONObject().put("state", s);
            if (detail != null) o.put("detail", detail);
            emit(o);
        } catch (Exception ignored) { }
    }

    private static void emit(JSONObject frame) {
        StateSink k = sink;
        if (k != null) { try { k.onState(frame); } catch (Exception ignored) { } }
    }

    // ---- GodotHost -------------------------------------------------------------------------------------

    @Override public Activity getActivity() { return activity; }
    @Override public Godot getGodot() { return godot; }
    // NO --main-pack: the official library aborts on a filesystem main pack ("compiled without support for path
    // overrides" — apk-see, 2026-09-06). The engine starts the LOADER project baked into assets/ (template/
    // godot-loader), which asks pack() and loads it through ProjectSettings.load_resource_pack — the mod/DLC path.
    // On the EMULATOR (the APK eye) the engine renders with OpenGL 3: SwiftShader's Vulkan never presents a frame
    // ("Couldn't present to Vulkan queue", a SurfaceView with no buffer — SurfaceFlinger, 2026-09-06), while its
    // GLES does — the WebView draws with it. A phone keeps Vulkan Mobile.
    @Override public List<String> getCommandLine() {
        List<String> out = new ArrayList<>();
        if (isEmulator()) { out.add("--rendering-method"); out.add("gl_compatibility"); out.add("--rendering-driver"); out.add("opengl3"); }
        return out;
    }
    private static boolean isEmulator() {
        String hw = String.valueOf(android.os.Build.HARDWARE), fp = String.valueOf(android.os.Build.FINGERPRINT);
        return hw.contains("ranchu") || hw.contains("goldfish") || fp.contains("generic") || fp.contains("emulator");
    }
    static String packPath() { return inst == null || inst.packPath == null ? "" : inst.packPath; }
    @Override public Set<GodotPlugin> getHostPlugins(Godot engine) { return plugin == null ? Collections.emptySet() : Collections.singleton(plugin); }
    @Override public void onGodotSetupCompleted() { log("setup completed"); }
    @Override public void onGodotMainLoopStarted() { log("main loop started"); activity.runOnUiThread(() -> { setState("running", null); pushParams(); }); }
    @Override public void onGodotForceQuit(Godot instance) { log("force quit"); activity.runOnUiThread(() -> { setState("failed", "engine quit"); }); }
    @Override public void onGodotRestartRequested(Godot instance) { log("restart requested"); }

    // ---- the pack --------------------------------------------------------------------------------------

    /** Fetch the pack unless the server says the cached one is current (ETag / Last-Modified kept beside it).
     *  @return true when new bytes landed, false when the cache was validated; throws when neither is possible
     *  and no cache exists — with a cache, a dead network keeps the last pack (the page still works offline). */
    private static boolean download(String url, File into) throws Exception {
        File meta = new File(into.getPath() + ".etag");
        String etag = null, modified = null;
        if (into.length() > 0 && meta.length() > 0) {
            String[] m = new String(java.nio.file.Files.readAllBytes(meta.toPath()), "UTF-8").split("\n", 2);
            etag = m[0].isEmpty() ? null : m[0]; modified = m.length > 1 && !m[1].isEmpty() ? m[1] : null;
        }
        HttpURLConnection c;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000); c.setReadTimeout(60000);
            if (etag != null) c.setRequestProperty("If-None-Match", etag);
            if (modified != null) c.setRequestProperty("If-Modified-Since", modified);
            c.connect();
        } catch (Exception e) {
            if (into.length() > 0) { log("pack offline, keeping the cached one: " + e); return false; }
            throw e;
        }
        int code = c.getResponseCode();
        if (code == 304) return false;
        if (code != 200) { if (into.length() > 0) { log("pack http " + code + ", keeping the cached one"); return false; } throw new Exception("http " + code); }
        File tmp = new File(into.getPath() + ".part");
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        if (!tmp.renameTo(into)) throw new Exception("rename");
        String e2 = c.getHeaderField("ETag"), m2 = c.getHeaderField("Last-Modified");
        java.nio.file.Files.write(meta.toPath(), ((e2 == null ? "" : e2) + "\n" + (m2 == null ? "" : m2)).getBytes("UTF-8"));
        return true;
    }

    private static String sha8(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 4; i++) b.append(String.format("%02x", d[i]));
        return b.toString();
    }
}
