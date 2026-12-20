package apk.microspec;

import android.graphics.Bitmap;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** Holds the one screen-capture session CaptureService builds — a MediaProjection plus a single, persistent
 *  mirroring VirtualDisplay and its ImageReader. Android 14+ allows createVirtualDisplay once per projection
 *  and stops an idle projection, so the display is created once and kept alive by the foreground service;
 *  each shot just pulls the latest frame from the same reader. */
final class ScreenCap {
    private static MediaProjection projection;
    private static ImageReader reader;
    private static VirtualDisplay display;
    private static int w, h;
    static volatile boolean ready;

    static synchronized void set(MediaProjection mp, ImageReader r, VirtualDisplay vd, int width, int height) {
        teardown();
        projection = mp;
        reader = r;
        display = vd;
        w = width;
        h = height;
        ready = true;
    }

    static synchronized void teardown() {
        ready = false;
        try { if (display != null) display.release(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        display = null;
        reader = null;
        projection = null;
    }

    static byte[] capture() throws Exception {
        ImageReader r;
        int ww, hh;
        synchronized (ScreenCap.class) {
            if (!ready || reader == null) throw new Exception("needsProjection");
            r = reader;
            ww = w;
            hh = h;
        }
        Image image = null;
        for (int i = 0; i < 40 && image == null; i++) {
            image = r.acquireLatestImage();
            if (image == null) Thread.sleep(25);
        }
        if (image == null) throw new Exception("noFrame");
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowPadding = plane.getRowStride() - pixelStride * ww;
            Bitmap padded = Bitmap.createBitmap(ww + rowPadding / pixelStride, hh, Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(buf);
            Bitmap bmp = Bitmap.createBitmap(padded, 0, 0, ww, hh);
            padded.recycle();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            bmp.recycle();
            return out.toByteArray();
        } finally {
            image.close();
        }
    }
}
