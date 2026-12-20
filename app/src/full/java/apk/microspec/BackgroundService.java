package apk.microspec;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;

/**
 * The one thing a browser tab cannot do: keep working when the screen goes off.
 *
 * Android's price for that is a persistent notification, and it is the right price — the user can always
 * see what is running and kill it. targetSdk 29 is what keeps this simple: no foregroundServiceType to
 * declare, none of the Android 14 typing rules.
 *
 * Location is optional and lives HERE rather than in the page, because web geolocation stops the moment
 * the page is backgrounded — which is the entire reason this class exists. Fixes are counted and handed
 * to whoever is subscribed; nothing is stored, and nothing leaves the device from this side.
 */
public class BackgroundService extends Service {

    static final String ACTION_STOP = "apk.microspec.BG_STOP";
    private static final String NOTE_ID = "bg";

    static volatile boolean running = false;
    static volatile long since = 0;
    static volatile int fixes = 0;

    /** Set by ShellBridge while a page is subscribed to location.watch; null when nobody is listening. */
    static volatile LocationSink sink = null;

    interface LocationSink { void onFix(double lat, double lon, float acc, long at); }

    private LocationManager lm;
    private LocationListener listener;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }

        String title = intent == null ? "" : String.valueOf(intent.getStringExtra("title"));
        String body = intent == null ? "" : intent.getStringExtra("body");
        Notifier.ensureChannel(this);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, Notifier.CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
         .setSmallIcon(android.R.drawable.ic_dialog_info)
         .setOngoing(true)
         .setContentIntent(Notifier.openApp(this));
        if (body != null && !body.isEmpty()) b.setContentText(body);
        startForeground(Notifier.idOf(NOTE_ID), b.build());

        running = true;
        if (since == 0) since = System.currentTimeMillis();
        if (intent != null && intent.getBooleanExtra("location", false)) startLocation(intent);
        return START_STICKY;   // the system may restart us; the notification makes that visible
    }

    private void startLocation(Intent intent) {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        listener = new LocationListener() {
            @Override public void onLocationChanged(Location l) {
                fixes++;
                LocationSink s = sink;
                if (s != null) s.onFix(l.getLatitude(), l.getLongitude(), l.getAccuracy(), l.getTime());
            }
            @Override public void onStatusChanged(String p, int st, Bundle e) { }
            @Override public void onProviderEnabled(String p) { }
            @Override public void onProviderDisabled(String p) { }
        };
        long minMs = intent.getLongExtra("minMs", 10_000L);
        float minM = intent.getFloatExtra("minM", 10f);
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minMs, minM, listener); } catch (Exception ignored) { }
        try { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, minMs, minM, listener); } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        running = false;
        since = 0;
        if (lm != null && listener != null) { try { lm.removeUpdates(listener); } catch (Exception ignored) { } }
        lm = null;
        listener = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
