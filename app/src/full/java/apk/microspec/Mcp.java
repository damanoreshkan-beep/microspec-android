package apk.microspec;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The loopback server's Model Context Protocol face: a tiny JSON-RPC 2.0 handler so a model runner on the
 * device (a terminal such as Termux) can list and call the control-capability actions as tools. No streaming, no
 * sessions — one request, one JSON reply, because the only client is a process on the same phone reaching
 * 127.0.0.1. Each tool is one action dispatched through ShellBridge.local, which runs synchronously and
 * never touches the WebView, so this is safe off the UI thread.
 */
final class Mcp {

    private static final String PROTOCOL = "2025-06-18";

    // tool name -> action id. Short names because the model types them; the action id carries the dot.
    private static final String[][] TOOLS = {
        { "brightness", "control.brightness", "Set system screen brightness.",
          "{\"type\":\"object\",\"required\":[\"percent\"],\"properties\":{\"percent\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":100}}}" },
        { "volume", "control.volume", "Set the volume of one audio stream.",
          "{\"type\":\"object\",\"required\":[\"stream\",\"percent\"],\"properties\":{\"stream\":{\"type\":\"string\",\"enum\":[\"music\",\"ring\",\"alarm\",\"notification\",\"call\",\"system\"]},\"percent\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":100}}}" },
        { "torch", "control.torch", "Turn the camera flash on or off as a torch.",
          "{\"type\":\"object\",\"required\":[\"on\"],\"properties\":{\"on\":{\"type\":\"boolean\"}}}" },
        { "vibrate", "control.vibrate", "Vibrate for a number of milliseconds.",
          "{\"type\":\"object\",\"required\":[\"ms\"],\"properties\":{\"ms\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":5000}}}" },
        { "launch", "control.launch", "Open another installed app by its package name.",
          "{\"type\":\"object\",\"required\":[\"pkg\"],\"properties\":{\"pkg\":{\"type\":\"string\"}}}" },
        { "speak", "control.speak", "Speak a line of text aloud.",
          "{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\"},\"lang\":{\"type\":\"string\"}}}" },
        { "clip", "control.clip", "Write text to the clipboard.",
          "{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\"}}}" },
        { "settings", "control.settings", "Read ringer, rotation, timeout, font, brightness and airplane state.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "audit", "system.audit", "What on the device can watch it: accessibility services, admins, apps.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "info", "system.info", "What the device is and what the shell runs on.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "battery", "system.battery", "Battery level, charging and power-save state.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "wifi", "wifi.info", "Current Wi-Fi connection.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "apps", "control.apps", "Installed apps a launcher or a link can open, with the routes each manifest declares: schemes, hosts, paths. Pass pkg to read one app.",
          "{\"type\":\"object\",\"properties\":{\"pkg\":{\"type\":\"string\"}}}" },
        { "open", "control.open", "Open a URL or an app's route, in one package when pkg is given. overlay=false means Android keeps it off the screen from the background.",
          "{\"type\":\"object\",\"required\":[\"url\"],\"properties\":{\"url\":{\"type\":\"string\"},\"pkg\":{\"type\":\"string\"}}}" },
        { "filter", "control.filter", "Tint the screen a colour through the overlay, or clear it with on=false. full=true (default) covers the whole display including the bars; full=false tints only the app content area. Needs the overlay access.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"color\":{\"type\":\"string\"},\"alpha\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":100},\"full\":{\"type\":\"boolean\"}}}" },
        { "image", "control.image", "Show a full-screen image over everything (base64 PNG, JPEG, GIF or WebP in data; an animated GIF or WebP plays in a loop), or clear with on=false. Needs the overlay access. lock=true shows it ABOVE the lock screen instead and wakes the screen like an incoming call, with no overlay access; on=false clears it in either mode.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"data\":{\"type\":\"string\"},\"ref\":{\"type\":\"string\"},\"fit\":{\"type\":\"string\",\"enum\":[\"contain\",\"cover\"]},\"lock\":{\"type\":\"boolean\"}}}" },
        { "scene", "control.scene", "Show a full-screen image ABOVE the lock screen (base64 in data), waking the screen; three taps close it. off=true closes it. Draws over the keyguard, unlike image.",
          "{\"type\":\"object\",\"properties\":{\"data\":{\"type\":\"string\"},\"fit\":{\"type\":\"string\",\"enum\":[\"contain\",\"cover\"]},\"off\":{\"type\":\"boolean\"}}}" },
        { "taps", "control.taps", "Count screen taps via a transparent catcher so a looping scene can stop on a gesture. on adds it, reset zeroes, off removes; triple is true for three taps within ~1.5s.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"reset\":{\"type\":\"boolean\"}}}" },
        { "zones", "control.zones", "Touch zones over the whole screen via a transparent catcher: each zone is {key, x, y, w, h} in fractions 0..1 of the real screen; a touch inside one runs the zone's own run steps on the device at once (the same {do, args, wait} steps as run) and pushes its key, read with events; touches elsewhere are swallowed. A new call replaces the zones; on=false removes the catcher. Needs the overlay access. lock=true puts the zones on the image shown with image lock=true, above the lock screen, with no overlay access; zones sent first wait for that image, and while they are on its three-tap close is off.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"lock\":{\"type\":\"boolean\"},\"zones\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"required\":[\"key\",\"x\",\"y\",\"w\",\"h\"],\"properties\":{\"key\":{\"type\":\"string\"},\"x\":{\"type\":\"number\"},\"y\":{\"type\":\"number\"},\"w\":{\"type\":\"number\"},\"h\":{\"type\":\"number\"},\"run\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}}}}}}}" },
        { "audio", "control.audio", "Play an audio clip (base64 MP3, OGG or WAV in data), replacing any clip already playing, or stop it with on=false. stream media (default) plays on the media volume, alarm on the alarm volume, earpiece routes the voice to the call earpiece at the ear instead of the loudspeaker. loop repeats until stopped; a clip that ends on its own pushes the key audio.end, read with events. Returns the clip length in ms.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"data\":{\"type\":\"string\"},\"ref\":{\"type\":\"string\"},\"stream\":{\"type\":\"string\",\"enum\":[\"media\",\"alarm\",\"earpiece\"]},\"loop\":{\"type\":\"boolean\"}}}" },
        { "events", "control.events", "Drain the trigger-hook queue: keys fired at the server /t/<key> URL (a link, NFC tag, routine, shortcut) and the volume keys (vol+/vol-) when the accessibility service is on. wait blocks up to that many seconds to long-poll; default 0.",
          "{\"type\":\"object\",\"properties\":{\"wait\":{\"type\":\"integer\"}}}" },
        { "access", "control.access", "Whether the accessibility service is on — it forwards the volume keys as events even when locked and powers nav/tap/swipe/type/screen. ask opens the Accessibility settings to turn it on.",
          "{\"type\":\"object\",\"properties\":{\"ask\":{\"type\":\"boolean\"}}}" },
        { "nav", "control.nav", "Global navigation via accessibility: back, home, recents, notifications, quicksettings, lock, power, split, dismissshade, allapps, and the d-pad (dpadup/dpaddown/dpadleft/dpadright/dpadcenter).",
          "{\"type\":\"object\",\"required\":[\"action\"],\"properties\":{\"action\":{\"type\":\"string\",\"enum\":[\"back\",\"home\",\"recents\",\"notifications\",\"quicksettings\",\"lock\",\"power\",\"split\",\"dismissshade\",\"allapps\",\"dpadup\",\"dpaddown\",\"dpadleft\",\"dpadright\",\"dpadcenter\"]}}}" },
        { "tap", "control.tap", "Tap at a screen pixel via accessibility. Needs access on.",
          "{\"type\":\"object\",\"required\":[\"x\",\"y\"],\"properties\":{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}}" },
        { "swipe", "control.swipe", "Swipe between two points over ms milliseconds. Needs access on.",
          "{\"type\":\"object\",\"required\":[\"x1\",\"y1\",\"x2\",\"y2\"],\"properties\":{\"x1\":{\"type\":\"integer\"},\"y1\":{\"type\":\"integer\"},\"x2\":{\"type\":\"integer\"},\"y2\":{\"type\":\"integer\"},\"ms\":{\"type\":\"integer\"}}}" },
        { "type", "control.type", "Set the text of the focused field via accessibility. Needs access on.",
          "{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\"}}}" },
        { "screen", "control.screen", "Read on-screen nodes: text, description, class, bounds, clickable. Needs access on.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "wake", "control.wake", "Turn the screen on (wake the display) without unlocking.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "run", "control.run", "The portal: run a sequence of other control actions on the device. steps is [{do, args, wait(ms)}], repeat loops (0=until stopped), after runs once at the end, stop stops it.",
          "{\"type\":\"object\",\"properties\":{\"steps\":{\"type\":\"array\"},\"repeat\":{\"type\":\"integer\"},\"after\":{\"type\":\"array\"},\"stop\":{\"type\":\"boolean\"}}}" },
        { "click", "control.click", "Find a node whose text or description contains the query and act on it: action defaults to click, or longclick, focus, copy, paste, cut, expand, collapse, dismiss, select. Needs access on.",
          "{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\"},\"action\":{\"type\":\"string\",\"enum\":[\"click\",\"longclick\",\"focus\",\"copy\",\"paste\",\"cut\",\"expand\",\"collapse\",\"dismiss\",\"select\"]}}}" },
        { "scroll", "control.scroll", "Scroll the scrollable content forward or backward. Needs access on.",
          "{\"type\":\"object\",\"required\":[\"dir\"],\"properties\":{\"dir\":{\"type\":\"string\",\"enum\":[\"forward\",\"backward\"]}}}" },
        { "notifs", "control.notifs", "Read the notifications the accessibility service has seen: pkg, title, text. Needs access on.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "foreground", "control.foreground", "The app on screen now: package and current window class. Needs access on.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "record", "control.record", "Record the screen to an MP4 in the app files. on starts (opens the consent first time), off stops and returns the path. Video only.",
          "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"},\"off\":{\"type\":\"boolean\"}}}" },
        { "rotation", "control.rotation", "Lock the screen to portrait or landscape, or return it to auto.",
          "{\"type\":\"object\",\"required\":[\"lock\"],\"properties\":{\"lock\":{\"type\":\"string\",\"enum\":[\"auto\",\"portrait\",\"landscape\"]}}}" },
        { "ringer", "control.ringer", "Set the ringer to normal, vibrate or silent.",
          "{\"type\":\"object\",\"required\":[\"mode\"],\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"normal\",\"vibrate\",\"silent\"]}}}" },
        { "dnd", "control.dnd", "Set Do Not Disturb: all, priority, none or alarms. Needs notification-policy access; ask opens its screen.",
          "{\"type\":\"object\",\"required\":[\"filter\"],\"properties\":{\"filter\":{\"type\":\"string\",\"enum\":[\"all\",\"priority\",\"none\",\"alarms\"]},\"ask\":{\"type\":\"boolean\"}}}" },
        { "media", "control.media", "Send a media key to the current player: play, pause, playpause, next, prev, stop.",
          "{\"type\":\"object\",\"required\":[\"key\"],\"properties\":{\"key\":{\"type\":\"string\",\"enum\":[\"play\",\"pause\",\"playpause\",\"next\",\"prev\",\"stop\"]}}}" },
        { "lock", "control.lock", "Lock the screen now through device-admin. ask opens the grant screen when it is off.",
          "{\"type\":\"object\",\"properties\":{\"ask\":{\"type\":\"boolean\"}}}" },
        { "contacts", "control.contacts", "Read the address book, name and number, optional query. Needs the Contacts permission.",
          "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"}}}" },
        { "calendar", "control.calendar", "Read upcoming calendar events over the next days. Needs the Calendar permission.",
          "{\"type\":\"object\",\"properties\":{\"days\":{\"type\":\"integer\"}}}" },
        { "call", "control.call", "Place a call; dials directly with the Phone permission, else opens the dialer filled in.",
          "{\"type\":\"object\",\"required\":[\"number\"],\"properties\":{\"number\":{\"type\":\"string\"}}}" },
        { "screenshot", "control.screenshot", "Capture the screen as a base64 PNG. Silent when the accessibility service is on (no dialog); otherwise the first call asks for the one-time capture consent and returns granted=false, so call again after Allow.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "assets_has", "assets.has", "Which of these sha256 hashes the on-device asset store already holds: returns have and missing. Send only the missing ones with assets_put, then pass ref instead of data to image or audio.",
          "{\"type\":\"object\",\"required\":[\"hashes\"],\"properties\":{\"hashes\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}}" },
        { "assets_put", "assets.put", "Store one file in the on-device asset store under its sha256 hash (lowercase hex). The bytes are checked against the hash and kept across restarts, so a file crosses Wi-Fi or the mesh once.",
          "{\"type\":\"object\",\"required\":[\"hash\",\"data\"],\"properties\":{\"hash\":{\"type\":\"string\"},\"data\":{\"type\":\"string\"}}}" },
        { "assets_get", "assets.get", "One file from the on-device asset store by its sha256, as base64. Any tool that takes data also takes ref, so reading a file back is rarely needed.",
          "{\"type\":\"object\",\"required\":[\"ref\"],\"properties\":{\"ref\":{\"type\":\"string\"}}}" },
        { "scene_save", "scene.save", "Store a named scene on the device: steps are the same [{do, args, wait(ms)}] that run takes, with images and audio by asset ref. The same id replaces it; scenes stay across restarts.",
          "{\"type\":\"object\",\"required\":[\"id\",\"steps\"],\"properties\":{\"id\":{\"type\":\"string\",\"pattern\":\"^[A-Za-z0-9._-]{1,64}$\"},\"steps\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}}}}" },
        { "scene_list", "scene.list", "The scenes stored on the device, each {id, steps}.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "scene_drop", "scene.drop", "Delete a stored scene.",
          "{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"string\"}}}" },
        { "scene_run", "scene.run", "Run a stored scene now, replacing any run in progress.",
          "{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"string\"}}}" },
        { "trigger_set", "trigger.set", "Run a stored scene when the device hears a BLE beacon: manufacturer data under company 0xFFFF whose payload is ASCII MS + the beacon id (1-8 ASCII). Each run pushes beacon:<id>, read with events; at most one run per beacon per 3 s. A background scan keeps listening while any trigger exists, through screen off and reboot. missing lists what stops it hearing: bluetoothOff, locationOff, BLUETOOTH_SCAN, ACCESS_FINE_LOCATION, ACCESS_BACKGROUND_LOCATION, serviceStart.",
          "{\"type\":\"object\",\"required\":[\"beacon\",\"scene\"],\"properties\":{\"beacon\":{\"type\":\"string\",\"pattern\":\"^[!-~]{1,8}$\"},\"scene\":{\"type\":\"string\"}}}" },
        { "trigger_list", "trigger.list", "The beacon triggers, each {beacon, scene}, whether the background scan is listening, and what it is missing.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "trigger_drop", "trigger.drop", "Remove the trigger of one beacon id; the scan stops with the last trigger.",
          "{\"type\":\"object\",\"required\":[\"beacon\"],\"properties\":{\"beacon\":{\"type\":\"string\"}}}" },
        { "mesh_peers", "mesh.state", "The BLE mesh on this device: whether it runs, this node's peerID and nick, and the peers reachable now, each {peerID, nick}. Start it from the OS app.",
          "{\"type\":\"object\",\"properties\":{}}" },
        { "mesh_call", "mesh.call", "Run one tool on a peer over the BLE mesh, no Wi-Fi needed: peer is its peerID from mesh_peers, tok the bridge token shown on that device, name a tool name from this list (vibrate) and args its arguments. The peer must have its mesh bridge on. Large args or results travel in parts and take minutes; timeout is in seconds, default 300. Returns the peer's result.",
          "{\"type\":\"object\",\"required\":[\"peer\",\"tok\",\"name\"],\"properties\":{\"peer\":{\"type\":\"string\"},\"tok\":{\"type\":\"string\"},\"name\":{\"type\":\"string\"},\"args\":{\"type\":\"object\"},\"timeout\":{\"type\":\"integer\",\"minimum\":1}}}" },
    };

    static String actionOf(String tool) {
        for (String[] t : TOOLS) if (t[0].equals(tool)) return t[1];
        return null;
    }

    /** Handle one JSON-RPC request. Returns the reply JSON, or null for a notification (the caller sends 202). */
    static String handle(Context ctx, String body) {
        JSONObject req;
        try { req = new JSONObject(body); } catch (Exception e) { return error(null, -32700, "parse error"); }
        String method = req.optString("method", "");
        Object id = req.opt("id");
        if (id == null) return null;                       // a notification: initialized, cancelled — nothing to answer

        try {
            if ("initialize".equals(method)) {
                JSONObject r = new JSONObject()
                        .put("protocolVersion", PROTOCOL)
                        .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                        .put("serverInfo", new JSONObject().put("name", "microspec-os").put("version", String.valueOf(Catalogue.BRIDGE_VERSION)));
                return result(id, r);
            }
            if ("tools/list".equals(method)) {
                JSONArray tools = new JSONArray();
                for (String[] t : TOOLS) {
                    tools.put(new JSONObject().put("name", t[0]).put("description", t[2]).put("inputSchema", new JSONObject(t[3])));
                }
                return result(id, new JSONObject().put("tools", tools));
            }
            if ("tools/call".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                String name = params == null ? "" : params.optString("name", "");
                String action = actionOf(name);
                if (action == null) return callError(id, "unknown tool: " + name);
                JSONObject args = params.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                try {
                    JSONObject value = ShellBridge.local(ctx, action, args);
                    JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", value.toString()));
                    return result(id, new JSONObject().put("content", content));
                } catch (Exception e) {
                    return callError(id, String.valueOf(e.getMessage()));
                }
            }
            return error(id, -32601, "method not found: " + method);
        } catch (Exception e) {
            return error(id, -32603, String.valueOf(e.getMessage()));
        }
    }

    private static String result(Object id, JSONObject r) throws Exception {
        return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r).toString();
    }

    private static String callError(Object id, String message) throws Exception {
        // A tool that failed is reported INSIDE the result with isError, not as a protocol error, so the
        // model sees the message and can react rather than the whole call being rejected.
        JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", message));
        return result(id, new JSONObject().put("content", content).put("isError", true));
    }

    private static String error(Object id, int code, String message) {
        try {
            JSONObject e = new JSONObject().put("code", code).put("message", message);
            return new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id).put("error", e).toString();
        } catch (Exception ex) { return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"encode\"}}"; }
    }
}
