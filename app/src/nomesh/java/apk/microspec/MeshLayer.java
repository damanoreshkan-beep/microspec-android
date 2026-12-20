package apk.microspec;

import android.content.Intent;
import android.widget.FrameLayout;

import org.json.JSONObject;

/**
 * lite / full / godot: no vendored transport, and this file is why that is a BUILD fact. The `mesh` flavour
 * links bitchat's stack and supplies the real MeshLayer in src/mesh; these flavours do not, so ShellBridge's
 * mesh.* call sites resolve to this no-op and the bridge answers every mesh.* action with `unavailable` —
 * honest, and reported by system.info as an action this build lacks. Mirrors src/nogodot/GodotLayer.
 */
final class MeshLayer {
    static final boolean PRESENT = false;

    interface Ev { void on(JSONObject frame); }
    static Ev peers, messages, receipts;

    static void attach(MainActivity a, FrameLayout root) { }
    static void context(android.content.Context c) { }
    static void onStart() { } static void onResume() { } static void onPause() { } static void onStop() { }
    static void onDestroy() { }
    static boolean onBackPressed() { return false; }
    static void onRequestPermissionsResult(int code, String[] p, int[] r) { }
    static void onActivityResult(int code, int resultCode, Intent data) { }

    static JSONObject start(JSONObject args, String allowedOrigin) throws Exception { throw new Exception("unavailable"); }
    static JSONObject stop() throws Exception { throw new Exception("unavailable"); }
    static JSONObject state() throws Exception { throw new Exception("unavailable"); }
    static JSONObject setNick(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject sendPublic(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject sendPrivate(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject bridge(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject call(JSONObject args) throws Exception { throw new Exception("unavailable"); }
}
