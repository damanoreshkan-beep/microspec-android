package apk.microspec;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

/** Transparent, no-UI activity whose only job is to obtain the one-time screen-capture consent and hand the
 *  result to CaptureService, which starts foreground and builds the session. The order matters on Android
 *  14+: the consent intent runs first, then the foreground service, then getMediaProjection inside it. The
 *  bridge launches this while the app is in the foreground, so the system dialog comes forward. */
public class ProjectionActivity extends Activity {
    private static final int REQ = 7001;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (m == null) { finish(); return; }
        startActivityForResult(m.createScreenCaptureIntent(), REQ);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ && res == RESULT_OK && data != null) {
            boolean rec = "rec".equals(getIntent().getStringExtra("for"));
            Intent svc = new Intent(this, rec ? RecordService.class : CaptureService.class)
                    .putExtra("code", res).putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
        }
        finish();
    }
}
