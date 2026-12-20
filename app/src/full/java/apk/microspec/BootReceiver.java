package apk.microspec;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * A reboot wipes every pending alarm from the OS, so without this an offline reminder silently stops
 * being a reminder — the failure a user only notices by the thing that never happened.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        if (action.equals(Intent.ACTION_BOOT_COMPLETED) || action.equals("android.intent.action.QUICKBOOT_POWERON")) {
            Alarms.rescheduleAll(ctx);
            Node.restore(ctx);
        }
        if (action.equals(Intent.ACTION_MY_PACKAGE_REPLACED)) Node.restore(ctx);
    }
}
