package apk.microspec;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * The phone as a node that keeps itself up. The loopback MCP server, the BLE mesh and the mesh bridge each
 * remember being on; a reinstall, a reboot or a fresh process brings back whatever was on without the page
 * or a person touching the screen, so a phone reached only over the mesh stays reachable.
 */
final class Node {
    private Node() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("ms-node", Context.MODE_PRIVATE);
    }

    static void remember(Context c, String key, boolean on) {
        if (c != null) prefs(c).edit().putBoolean(key, on).apply();
    }

    static void rememberPort(Context c, int port) {
        if (c != null) prefs(c).edit().putInt("port", port).apply();
    }

    static synchronized void restore(Context c) {
        Context app = c.getApplicationContext();
        SharedPreferences s = prefs(app);
        MeshLayer.context(app);
        if (s.getBoolean("mcp", false) && !LanServer.running()) {
            try { LanServer.start(app, new JSONObject().put("port", s.getInt("port", 8765)).put("loopback", true).put("mcp", true)); }
            catch (Exception e) { ShellBridge.log("node mcp " + e); }
        }
        if (s.getBoolean("mesh", false)) {
            try {
                MeshLayer.start(new JSONObject(), null);
                if (s.getBoolean("bridge", false)) MeshLayer.bridge(new JSONObject().put("on", true));
            } catch (Exception e) {
                ShellBridge.log("node mesh " + e);
            }
        }
        if (Scenes.armed(app) && !BeaconService.running) Scenes.sync(app);
    }
}
