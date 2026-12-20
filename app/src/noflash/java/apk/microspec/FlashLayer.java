package apk.microspec;

import android.content.Context;

import org.json.JSONObject;

/**
 * lite / full / godot / mesh: no vendored ESP loader, and this file is why that is a BUILD fact. The `flash`
 * flavour links EspToolbox's module and supplies the real FlashLayer in src/flash; these flavours do not, so
 * ShellBridge's flash.* call sites resolve to this no-op and the bridge answers `unavailable` — honest, and
 * reported by system.info as an action this build lacks. Mirrors src/nogodot and src/nomesh.
 */
final class FlashLayer {
    static final boolean PRESENT = false;

    interface Ev { void on(JSONObject frame); }
    static Ev progress;

    interface Sink { void done(boolean ok, JSONObject value, String code, String detail); }

    static void run(Context ctx, JSONObject args, Sink sink) {
        sink.done(false, null, "unavailable", "this build has no flasher");
    }
}
