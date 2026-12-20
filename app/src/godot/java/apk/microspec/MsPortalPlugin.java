package apk.microspec;

import org.godotengine.godot.Godot;
import org.godotengine.godot.plugin.GodotPlugin;
import org.godotengine.godot.plugin.SignalInfo;
import org.godotengine.godot.plugin.UsedByGodot;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * The project's window onto the shell — a host plugin, registered by GodotLayer as the engine starts, so the
 * project reaches it as `Engine.get_singleton("MsPortal")`.
 *
 *   shell → project: SIGNALS. `set(key, json)` (a preset, a knob, a mode — the page's godot.set), `input(json)`
 *   (a gesture the page relayed), `save(name)` (the page's godot.save), `stop()`.
 *   project → shell: METHODS. `state(json)` (running / fps / a failure — forwarded to godot.state),
 *   `saved(name, base64png)` (a small frame the project rendered for a save — written to Downloads here),
 *   `savedFile(name, path)` (a still at the sensor's full size, written by the project to its user:// dir —
 *   streamed into Downloads and deleted).
 *
 * The names are what GDScript calls, exactly: no snake/camel coercion happens across this boundary.
 */
public final class MsPortalPlugin extends GodotPlugin {
    MsPortalPlugin(Godot godot) { super(godot); }

    @Override public String getPluginName() { return "MsPortal"; }

    @Override public Set<SignalInfo> getPluginSignals() {
        return new HashSet<>(Arrays.asList(
            new SignalInfo("set", String.class, String.class),
            new SignalInfo("input", String.class),
            new SignalInfo("save", String.class),
            new SignalInfo("stop")
        ));
    }

    void set(String key, String json) { emitSignal("set", key, json); }
    void input(String json) { emitSignal("input", json); }
    void save(String name) { emitSignal("save", name); }
    void stop() { emitSignal("stop"); }

    /** The loader asks which pack the page started — loaded by the project itself (load_resource_pack), because
     *  the library refuses a filesystem --main-pack. */
    @UsedByGodot
    public String pack() { return GodotLayer.packPath(); }

    @UsedByGodot
    public void state(String json) { GodotLayer.onProjectState(json); }

    @UsedByGodot
    public void saved(String name, String base64) { GodotLayer.onProjectSaved(name, base64); }

    /** A frame the project wrote to its user:// dir — moved into Downloads as a stream, never through a string:
     *  a still at the sensor's full size is tens of megabytes. */
    @UsedByGodot
    public void savedFile(String name, String path) { GodotLayer.onProjectSavedFile(name, path); }
}
