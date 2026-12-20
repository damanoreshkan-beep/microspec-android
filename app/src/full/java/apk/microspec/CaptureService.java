package apk.microspec;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

/** The foreground service that keeps a screen-capture session alive. Android 14+ stops an idle projection
 *  and requires the capture to run inside a foreground service of type mediaProjection, so this starts
 *  foreground first, then takes the projection, then builds the one persistent half-resolution mirror the
 *  bridge reads frames from. */
public class CaptureService extends Service {
    private static final String NOTE_ID = "ms-capture";

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(Notifier.idOf(NOTE_ID), note());
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        if (data == null) { stopSelf(); return START_NOT_STICKY; }
        try {
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            MediaProjection mp = m.getMediaProjection(code, data);
            Handler h = new Handler(Looper.getMainLooper());
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { ScreenCap.teardown(); stopSelf(); }
            }, h);
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            int scale = 2;
            int w = dm.widthPixels / scale, hh = dm.heightPixels / scale, dens = dm.densityDpi / scale;
            ImageReader reader = ImageReader.newInstance(w, hh, PixelFormat.RGBA_8888, 2);
            VirtualDisplay vd = mp.createVirtualDisplay("ms-cap", w, hh, dens,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, h);
            ScreenCap.set(mp, reader, vd, w, hh);
        } catch (Exception e) {
            ShellBridge.log("capture " + e);
            ScreenCap.teardown();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification note() {
        Notifier.ensureChannel(this);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, Notifier.CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("microspec OS")
                .setContentText("Screen capture ready")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
