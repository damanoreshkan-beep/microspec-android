package apk.microspec;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/** The portal behind control.run: runs a sequence of other control actions on the device, looping and
 *  self-timed, so any behaviour is a payload instead of a new action. A single worker thread runs at a
 *  time; a new run, a stop, or a scene's three-tap close ends it, then the optional after steps run once. */
final class Run {
    private static volatile Thread worker;
    private static volatile boolean stop;

    static synchronized JSONObject start(Context ctx, JSONObject args) throws Exception {
        if (args.optBoolean("stop", false)) {
            stopAll();
            return new JSONObject().put("running", false);
        }
        stopAll();
        final Context app = ctx.getApplicationContext();
        final JSONArray steps = args.optJSONArray("steps");
        final JSONArray after = args.optJSONArray("after");
        final int repeat = Math.max(0, args.optInt("repeat", 1));
        if (steps == null || steps.length() == 0) return new JSONObject().put("running", false);
        stop = false;
        worker = new Thread(() -> {
            try {
                int n = 0;
                while (!stop && (repeat == 0 || n < repeat)) {
                    runList(app, steps, true);
                    n++;
                }
            } catch (Exception ignored) { }
            Thread.interrupted();   // clear the stop interrupt so the cleanup steps can run
            try { if (after != null) runList(app, after, false); } catch (Exception ignored) { }
        }, "ms-run");
        worker.start();
        return new JSONObject().put("running", true);
    }

    private static void runList(Context app, JSONArray list, boolean respectStop) throws Exception {
        for (int i = 0; i < list.length() && (!respectStop || !stop); i++) {
            JSONObject step = list.optJSONObject(i);
            if (step == null) continue;
            String act = step.optString("do", "");
            if (act.isEmpty() || "control.run".equals(act)) continue;
            JSONObject a = step.optJSONObject("args");
            if (a == null) a = new JSONObject();
            try { ShellBridge.control(app, act, a); } catch (Exception ignored) { }
            long wait = step.optLong("wait", 0);
            while (wait > 0 && (!respectStop || !stop)) {
                long slice = Math.min(50, wait);
                Thread.sleep(slice);
                wait -= slice;
            }
        }
    }

    static void stopAll() {
        stop = true;
        Thread w = worker;
        worker = null;
        if (w != null) w.interrupt();
    }
}
