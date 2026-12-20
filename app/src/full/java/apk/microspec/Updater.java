package apk.microspec;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Base64;

import org.json.JSONObject;

import java.io.OutputStream;

/**
 * Self-update. The page builds an APK for its OWN start URL, and since the package name is a digest of
 * that URL (see pkgid.js) Android treats the result as an update of this app rather than a second copy.
 *
 * PackageInstaller's session API is used deliberately over an ACTION_VIEW on a file: it takes the bytes
 * as a stream, so there is no FileProvider, no exported content URI and no AndroidX. What it cannot do
 * is install silently — a normal app never can — so Android shows its own confirmation, every time.
 *
 * The shell does not fetch. The page already holds the bytes (it is the half that talks to the network),
 * and keeping it that way means the shell has no idea what a URL is.
 */
final class Updater {

    static JSONObject update(Context ctx, JSONObject args) throws Exception {
        byte[] apk = Base64.decode(args.getString("base64"), Base64.DEFAULT);
        if (apk.length < 1024) throw new Exception("apk too small: " + apk.length);

        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setSize(apk.length);
        if (Build.VERSION.SDK_INT >= 26) params.setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER);

        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        try {
            OutputStream out = session.openWrite("apk", 0, apk.length);
            try { out.write(apk); session.fsync(out); } finally { out.close(); }

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;   // the installer fills in its extras
            PendingIntent pi = PendingIntent.getBroadcast(ctx, id, new Intent(ctx, InstallReceiver.class), flags);
            session.commit(pi.getIntentSender());
        } finally {
            session.close();
        }
        // "started", not "installed": the confirmation dialog is the user's, and the outcome arrives later
        // in InstallReceiver. Resolving with success here would report a decision nobody has made yet.
        return new JSONObject().put("started", true);
    }
}
