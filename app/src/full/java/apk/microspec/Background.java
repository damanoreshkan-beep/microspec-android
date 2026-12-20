package apk.microspec;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

/** The three calls behind the `background` capability; the work itself lives in BackgroundService. */
final class Background {

    static JSONObject start(Context ctx, JSONObject args) throws Exception {
        Intent i = new Intent(ctx, BackgroundService.class)
                .putExtra("title", args.getString("title"))
                .putExtra("body", args.optString("body", ""))
                .putExtra("location", args.optBoolean("location", false))
                .putExtra("minMs", args.optLong("minMs", 10_000L))
                .putExtra("minM", (float) args.optDouble("minM", 10));
        // From API 26 a background start must be the foreground kind, and startForeground() has 5 seconds
        // to follow — the service does it first thing in onStartCommand.
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        return new JSONObject().put("running", true);
    }

    static JSONObject stop(Context ctx) throws Exception {
        ctx.stopService(new Intent(ctx, BackgroundService.class));
        BackgroundService.sink = null;
        return new JSONObject().put("running", false);
    }

    static JSONObject status() throws Exception {
        return new JSONObject()
                .put("running", BackgroundService.running)
                .put("since", BackgroundService.since)
                .put("fixes", BackgroundService.fixes);
    }
}
