package apk.microspec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

/** System notifications — the capability WebView does not have in any form. */
final class Notifier {

    static final String CHANNEL = "microspec";

    /** A page-chosen string id maps to a stable int; same id → replaces, rather than stacking. */
    static int idOf(String id) {
        return (id == null || id.isEmpty()) ? 1 : (id.hashCode() & 0x7fffffff);
    }

    static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Notifications", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Reminders and alerts from this app");
        nm.createNotificationChannel(ch);
    }

    /** Tapping a notification opens the app, rather than doing nothing at all. */
    static PendingIntent openApp(Context ctx) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(ctx, 0, i, flags);
    }

    static void post(Context ctx, String id, String title, String body, boolean ongoing) {
        ensureChannel(ctx);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);
        b.setContentTitle(title)
         .setSmallIcon(android.R.drawable.ic_dialog_info)   // framework icon: the template ships no drawables
         .setAutoCancel(!ongoing)
         .setOngoing(ongoing)
         .setContentIntent(openApp(ctx));
        if (body != null && !body.isEmpty()) b.setContentText(body);
        ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).notify(idOf(id), b.build());
    }

    static JSONObject show(Context ctx, JSONObject args) throws Exception {
        String id = args.optString("id", "n" + System.currentTimeMillis());
        post(ctx, id, args.getString("title"), args.optString("body", ""), args.optBoolean("ongoing", false));
        return new JSONObject().put("id", id);
    }

    static JSONObject cancel(Context ctx, JSONObject args) throws Exception {
        ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(idOf(args.getString("id")));
        return new JSONObject().put("ok", true);
    }
}
