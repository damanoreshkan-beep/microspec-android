package apk.microspec;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

/** The two calls behind the `media` capability; the session itself lives in MediaService. */
final class Media {

    static JSONObject show(Context ctx, JSONObject args) throws Exception {
        Intent i = new Intent(ctx, MediaService.class)
                .putExtra("title", args.getString("title"))
                .putExtra("artist", args.optString("artist", ""))
                .putExtra("album", args.optString("album", ""))
                .putExtra("playing", args.optBoolean("playing", true))
                .putExtra("prev", args.optBoolean("prev", false))
                .putExtra("next", args.optBoolean("next", false));
        String artwork = args.optString("artwork", "");
        if (!artwork.isEmpty() && artwork.length() <= 196608) i.putExtra("artwork", artwork);
        // A running service is UPDATED in place, never restarted. From Android 12 a foreground service may
        // not be STARTED from the background, and the reconnect path does exactly that: the stream drops
        // while the phone is in a pocket, the page rebuilds its element and re-announces what is playing.
        // Handing the intent to the live instance is a notify() on the same id — the documented way to
        // change a foreground notification, and not a service start at all.
        MediaService live = MediaService.instance;
        if (live != null) { live.update(i); return new JSONObject().put("ok", true); }
        // The first call, which in practice is a tap: from API 26 a start must be the foreground kind, and
        // startForeground() has five seconds to follow — onStartCommand does it before anything else.
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        return new JSONObject().put("ok", true);
    }

    static JSONObject hide(Context ctx) throws Exception {
        ctx.stopService(new Intent(ctx, MediaService.class));
        MediaService.sink = null;
        return new JSONObject().put("ok", true);
    }
}
