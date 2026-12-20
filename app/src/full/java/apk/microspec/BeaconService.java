package apk.microspec;

import android.app.Notification;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public class BeaconService extends Service {

    private static final String NOTE_ID = "beacon";
    private static final long RENEW_MS = 25 * 60_000L;

    static volatile boolean running = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable renew = new Runnable() {
        @Override public void run() {
            Scenes.listen(BeaconService.this);
            handler.postDelayed(this, RENEW_MS);
        }
    };
    private BroadcastReceiver radio;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notifier.ensureChannel(this);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, Notifier.CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle("Listening for beacons")
         .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
         .setOngoing(true)
         .setContentIntent(Notifier.openApp(this));
        startForeground(Notifier.idOf(NOTE_ID), b.build());
        running = true;
        if (!Scenes.armed(this)) { stopSelf(); return START_NOT_STICKY; }
        if (radio == null) {
            radio = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                    if (s == BluetoothAdapter.STATE_ON) Scenes.listen(c);
                    else if (s == BluetoothAdapter.STATE_TURNING_OFF || s == BluetoothAdapter.STATE_OFF) Scenes.stopScan(c);
                }
            };
            registerReceiver(radio, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        }
        if (intent == null) Scenes.listen(this);
        handler.removeCallbacks(renew);
        handler.postDelayed(renew, RENEW_MS);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(renew);
        if (radio != null) { try { unregisterReceiver(radio); } catch (Exception ignored) { } radio = null; }
        Scenes.stopScan(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
