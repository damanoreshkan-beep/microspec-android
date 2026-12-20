package apk.microspec;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;

/** A full-screen image that shows ABOVE the keyguard — the one thing a system overlay cannot do. control.scene
 *  stores the bytes and launches it; control.image with lock stores a decoded drawable instead, and
 *  control.zones with lock stores touch zones this activity serves. It wakes the screen, draws over the lock,
 *  and closes on three quick taps while no zones are set (it receives touches directly, so no catcher overlay
 *  is needed). */
public class SceneActivity extends Activity {
    static volatile byte[] pending;
    static volatile String pendingFit = "cover";
    static volatile Drawable image;
    static volatile String imageFit = "contain";
    static volatile String[] zoneKeys;
    static volatile float[][] zoneRects;
    static volatile SceneActivity inst;

    private final long[] taps = new long[3];
    private int ti;
    private ImageView iv;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        inst = this;
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        iv = new ImageView(this);
        iv.setBackgroundColor(0xff000000);
        iv.setOnTouchListener((v, e) -> zoneTouch(e));
        show();
        setContentView(iv);
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        show();
    }

    private void show() {
        Drawable d = image;
        String fit;
        if (d != null) {
            iv.setImageDrawable(d);
            if (Build.VERSION.SDK_INT >= 28 && d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                ((android.graphics.drawable.AnimatedImageDrawable) d).start();
            }
            fit = imageFit;
        } else {
            byte[] data = pending;
            if (data != null) {
                Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bmp != null) iv.setImageBitmap(bmp);
            }
            fit = pendingFit;
        }
        iv.setScaleType("contain".equals(fit)
                ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
    }

    private boolean zoneTouch(MotionEvent e) {
        String[] keys = zoneKeys;
        float[][] rects = zoneRects;
        if (keys == null || rects == null) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            float fx = e.getRawX() / dm.widthPixels, fy = e.getRawY() / dm.heightPixels;
            for (int i = 0; i < keys.length && i < rects.length; i++) {
                float[] r = rects[i];
                if (fx >= r[0] && fx < r[2] && fy >= r[1] && fy < r[3]) { Control.zoneHit(this, i, keys[i]); break; }
            }
        }
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && zoneKeys == null) {
            long now = SystemClock.uptimeMillis();
            taps[ti % 3] = now;
            ti++;
            if (ti >= 3 && now - taps[(ti - 3) % 3] <= 1500) { Run.stopAll(); finish(); return true; }
        }
        return super.onTouchEvent(e);
    }

    @Override protected void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }
}
