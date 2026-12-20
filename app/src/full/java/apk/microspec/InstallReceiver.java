package apk.microspec;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/**
 * Where a self-update ends up. STATUS_PENDING_USER_ACTION is the normal first stop, not a failure: the
 * system hands back an intent for its own confirmation dialog, and without launching it the update would
 * sit forever looking like nothing happened.
 */
public class InstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);   // we are a receiver, not an activity
                try { ctx.startActivity(confirm); } catch (Exception ignored) { }
            }
        }
        // Success needs no message: the app is replaced and restarted by the system, which is the message.
    }
}
