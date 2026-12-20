package apk.microspec;

import android.content.Intent;
import android.widget.FrameLayout;

import org.json.JSONObject;

/**
 * lite and full: there is no engine, and this file is why that is a BUILD fact. The `godot` flavour links
 * org.godotengine:godot (~25 MB of native code) and supplies the real GodotLayer in src/godot; these two do
 * not, so MainActivity's and ShellBridge's call sites resolve to this no-op and the bridge answers every
 * godot.* action with `unavailable` — honest, and reported by system.info as an action this build lacks.
 */
final class GodotLayer {
    static final boolean PRESENT = false;

    /** What the bridge hands the state stream (godot.state); unused here. */
    interface StateSink { void onState(JSONObject frame); }
    static StateSink sink;

    static void attach(MainActivity activity, FrameLayout root) { }
    static void onStart() { }
    static void onResume() { }
    static void onPause() { }
    static void onStop() { }
    static void onDestroy() { }
    static boolean onBackPressed() { return false; }
    static void onRequestPermissionsResult(int code, String[] permissions, int[] results) { }
    static void onActivityResult(int code, int resultCode, Intent data) { }

    static JSONObject start(JSONObject args, String allowedOrigin) throws Exception { throw new Exception("unavailable"); }
    static JSONObject stop() throws Exception { throw new Exception("unavailable"); }
    static JSONObject set(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject input(JSONObject args) throws Exception { throw new Exception("unavailable"); }
    static JSONObject save(JSONObject args) throws Exception { throw new Exception("unavailable"); }
}
