package apk.microspec;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.File;

/** Records the screen to an MP4 in the app's own files, through a foreground mediaProjection service.
 *  control.record on opens the consent and starts it here; off stops it and the file path comes back. */
public class RecordService extends Service {
    static volatile boolean running;
    private static MediaProjection mp;
    private static MediaRecorder recorder;
    private static VirtualDisplay vd;
    private static String path;
    private static RecordService inst;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        inst = this;
        startForeground(Notifier.idOf("ms-record"), note());
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        if (data == null) { stopSelf(); return START_NOT_STICKY; }
        try {
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mp = m.getMediaProjection(code, data);
            Handler h = new Handler(Looper.getMainLooper());
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { teardown(); }
            }, h);
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            int scale = 2;
            int w = dm.widthPixels / scale, hh = dm.heightPixels / scale, dens = dm.densityDpi;
            path = new File(getExternalFilesDir(null), "ms-rec-" + System.currentTimeMillis() + ".mp4").getAbsolutePath();
            recorder = new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(path);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, hh);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(6_000_000);
            recorder.prepare();
            vd = mp.createVirtualDisplay("ms-rec", w, hh, dens,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, recorder.getSurface(), null, h);
            recorder.start();
            running = true;
        } catch (Exception e) {
            ShellBridge.log("record " + e);
            teardown();
        }
        return START_NOT_STICKY;
    }

    static String stop() {
        String p = running ? path : null;
        teardown();
        return p;
    }

    private static void teardown() {
        running = false;
        try { if (recorder != null) { recorder.stop(); recorder.release(); } } catch (Exception ignored) { }
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        try { if (mp != null) mp.stop(); } catch (Exception ignored) { }
        recorder = null;
        vd = null;
        mp = null;
        if (inst != null) { inst.stopSelf(); inst = null; }
    }

    private Notification note() {
        Notifier.ensureChannel(this);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, Notifier.CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("microspec OS")
                .setContentText("Recording the screen")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
