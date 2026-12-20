package apk.microspec;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import org.json.JSONObject;

/** The two system reads that are not a radio and not a file: where the user can change their mind, and
 *  what the battery is doing. */
final class Sys {

    /**
     * Android's own settings, for THIS app.
     *
     * The reason this exists: a runtime permission denied twice is denied FOREVER — requestPermissions
     * returns instantly with no dialog, so a screen that reports "blocked" and nothing else is a dead end
     * the user cannot leave. Deep-linking is the only exit, and it must land on the page that actually
     * holds the switch, which for exact alarms and install-unknown-apps is not the app page at all.
     */
    static JSONObject settings(Context ctx, JSONObject args) throws Exception {
        String page = args.getString("page");
        Uri self = Uri.parse("package:" + ctx.getPackageName());
        Intent i;
        switch (page) {
            case "location":      i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS); break;
            case "wifi":          i = new Intent(Settings.ACTION_WIFI_SETTINGS); break;
            case "bluetooth":     i = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS); break;
            case "battery":       i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); break;
            case "notifications":
                i = Build.VERSION.SDK_INT >= 26
                        ? new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName())
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self);
                break;
            case "alarms":
                // Exact alarms are a SPECIAL access from Android 12: granted on a settings screen, never
                // by a dialog. Below 31 there is no such screen and the app page is the honest fallback.
                i = Build.VERSION.SDK_INT >= 31
                        ? new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, self)
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self);
                break;
            case "install":
                i = Build.VERSION.SDK_INT >= 26
                        ? new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, self)
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self);
                break;
            default:              i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self); break;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(i);
        } catch (Exception e) {
            // Not every OEM ships every screen. Falling back to the app page beats an error the user
            // cannot act on — from there they can reach everything by hand.
            ShellBridge.log("settings " + page + " unavailable, falling back: " + e);
            ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        return new JSONObject().put("opened", true).put("page", page);
    }

    static JSONObject battery(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        Intent st = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = -1;
        boolean charging = false;
        if (st != null) {
            int raw = st.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = st.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (raw >= 0 && scale > 0) level = Math.round(raw * 100f / scale);
            int status = st.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
            int temp = st.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (temp != Integer.MIN_VALUE) o.put("temp", temp);
        }
        o.put("level", level).put("charging", charging);
        PowerManager pm = (PowerManager) ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            o.put("saver", pm.isPowerSaveMode());
            // The one that decides whether a foreground service survives the night, and the only battery
            // fact a page can act on: everything else is a number, this is a permission in disguise.
            o.put("unrestricted", pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));
        }
        return o;
    }
}
