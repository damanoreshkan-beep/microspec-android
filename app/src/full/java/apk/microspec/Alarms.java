package apk.microspec;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Wall-clock alarms that fire with the app closed, offline, and again after a reboot.
 *
 * This is the capability the whole APK exists for: the web has no local scheduled notification since
 * Chrome abandoned Notification Triggers, so "remind me at 08:00 with no server" is native-only.
 *
 * The shell OWNS this state (SharedPreferences), not the page — a page's storage can be cleared while
 * its alarms stay pending, so alarm.list is how a reloaded page rediscovers what it scheduled.
 */
final class Alarms {

    private static final String PREFS = "ms_alarms";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static PendingIntent intentFor(Context ctx, String id, String title, String body) {
        Intent i = new Intent(ctx, AlarmReceiver.class)
                .setAction("apk.microspec.ALARM." + id)      // distinct action → distinct PendingIntent
                .putExtra("id", id)
                .putExtra("title", title)
                .putExtra("body", body);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, Notifier.idOf(id), i, flags);
    }

    /**
     * Schedules, and reports whether it got an EXACT alarm. A screen that promises a time has to know:
     * under Doze an inexact alarm can drift by minutes, and quietly pretending otherwise is a lie the
     * user discovers at the wrong moment.
     */
    static JSONObject set(Context ctx, JSONObject args) throws Exception {
        String id = args.getString("id");
        long at = args.getLong("at");
        String title = args.getString("title");
        String body = args.optString("body", "");

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = intentFor(ctx, id, title, body);
        boolean exact = canExact(am);
        if (exact) {
            if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }

        JSONObject rec = new JSONObject().put("id", id).put("at", at).put("title", title);
        if (!body.isEmpty()) rec.put("body", body);
        prefs(ctx).edit().putString(id, rec.toString()).apply();
        return new JSONObject().put("id", id).put("at", at).put("exact", exact);
    }

    /** targetSdk 29 keeps exact alarms without SCHEDULE_EXACT_ALARM, but the user can still revoke them. */
    private static boolean canExact(AlarmManager am) {
        if (Build.VERSION.SDK_INT < 31) return true;
        try { return am.canScheduleExactAlarms(); } catch (Throwable t) { return false; }
    }

    static JSONObject cancel(Context ctx, JSONObject args) throws Exception {
        String id = args.getString("id");
        ((AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE)).cancel(intentFor(ctx, id, "", ""));
        prefs(ctx).edit().remove(id).apply();
        return new JSONObject().put("ok", true);
    }

    static JSONObject list(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (String v : prefs(ctx).getAll().values().toArray(new String[0])) {
            try { out.put(new JSONObject(v)); } catch (Exception ignored) { /* a corrupt row is not a crash */ }
        }
        return new JSONObject().put("alarms", out);
    }

    /** Fired once and done: drop it, so alarm.list never reports a past alarm as pending. */
    static void forget(Context ctx, String id) {
        prefs(ctx).edit().remove(id).apply();
    }

    /** A reboot clears every pending alarm from the OS. Put back the ones still in the future. */
    static void rescheduleAll(Context ctx) {
        long now = System.currentTimeMillis();
        for (String v : prefs(ctx).getAll().values().toArray(new String[0])) {
            try {
                JSONObject rec = new JSONObject(v);
                if (rec.getLong("at") <= now) { forget(ctx, rec.getString("id")); continue; }
                set(ctx, rec);
            } catch (Exception ignored) { /* skip the unreadable one, keep the rest */ }
        }
    }
}
