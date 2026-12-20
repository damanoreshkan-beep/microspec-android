package apk.microspec;

import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;

import org.json.JSONObject;

import java.util.Locale;

/** The launcher half of the shell: the small, permissionless controls a home app offers, plus brightness,
 *  which is the one that needs the special Modify-system-settings access. Every method is synchronous and
 *  returns the JSON the bridge hands back, so the loopback MCP server can answer a tools/call on its own
 *  thread without bouncing through the WebView. */
final class Control {

    static JSONObject brightness(Context ctx, JSONObject args) throws Exception {
        if (!Settings.System.canWrite(ctx)) {
            ctx.startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:" + ctx.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            throw new Exception("needsSettings");
        }
        int percent = clamp(args.getInt("percent"), 0, 100);
        if (!args.optBoolean("auto", false)) {
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        }
        Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS,
                Math.round(percent * 255f / 100f));
        return new JSONObject().put("percent", percent);
    }

    static JSONObject volume(Context ctx, JSONObject args) throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int stream = streamOf(args.getString("stream"));
        int max = am.getStreamMaxVolume(stream);
        int want = Math.round(clamp(args.getInt("percent"), 0, 100) * max / 100f);
        am.setStreamVolume(stream, want, 0);
        int got = am.getStreamVolume(stream);
        return new JSONObject().put("stream", args.getString("stream")).put("percent", Math.round(got * 100f / max));
    }

    static JSONObject torch(Context ctx, JSONObject args) throws Exception {
        boolean on = args.getBoolean("on");
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        for (String id : cm.getCameraIdList()) {
            Boolean has = cm.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE);
            if (Boolean.TRUE.equals(has)) { cm.setTorchMode(id, on); return new JSONObject().put("on", on); }
        }
        throw new Exception("unavailable");
    }

    static JSONObject vibrate(Context ctx, JSONObject args) throws Exception {
        long ms = clamp(args.getInt("ms"), 1, 5000);
        Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) throw new Exception("unavailable");
        if (Build.VERSION.SDK_INT >= 26) {
            android.media.AudioAttributes alarm = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ALARM).build();
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE), alarm);
        } else v.vibrate(ms);
        return new JSONObject().put("ms", ms);
    }

    static JSONObject launch(Context ctx, JSONObject args) throws Exception {
        String pkg = args.getString("pkg");
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) throw new Exception("unavailable");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        return new JSONObject().put("launched", true).put("pkg", pkg);
    }

    static JSONObject open(Context ctx, JSONObject args) throws Exception {
        android.net.Uri uri = android.net.Uri.parse(args.getString("url"));
        if (uri.getScheme() == null) throw new Exception("bad url");
        Intent i = new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String pkg = args.optString("pkg", "");
        if (!pkg.isEmpty()) i.setPackage(pkg);
        try { ctx.startActivity(i); } catch (android.content.ActivityNotFoundException e) { throw new Exception("unavailable"); }
        return new JSONObject().put("opened", true).put("overlay", Settings.canDrawOverlays(ctx));
    }

    static JSONObject overlay(Context ctx, JSONObject args) throws Exception {
        boolean granted = Settings.canDrawOverlays(ctx);
        if (!granted && args.optBoolean("ask", false)) {
            ctx.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + ctx.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        return new JSONObject().put("granted", granted);
    }

    private static TextToSpeech tts;
    private static volatile boolean ttsReady;

    static JSONObject speak(Context ctx, JSONObject args) throws Exception {
        final String text = args.getString("text");
        final String lang = args.optString("lang", "");
        if (tts == null) {
            tts = new TextToSpeech(ctx.getApplicationContext(), status -> ttsReady = status == TextToSpeech.SUCCESS);
        }
        Runnable say = () -> {
            if (!lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ms-" + System.currentTimeMillis());
        };
        if (ttsReady) say.run();
        else new Thread(() -> { for (int i = 0; i < 50 && !ttsReady; i++) { try { Thread.sleep(40); } catch (Exception ignored) { } } if (ttsReady) say.run(); }, "ms-tts").start();
        return new JSONObject().put("spoken", true);
    }

    static JSONObject clip(Context ctx, JSONObject args) throws Exception {
        String text = args.getString("text");
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("ms", text));
        return new JSONObject().put("bytes", text.getBytes("UTF-8").length);
    }

    static JSONObject settings(Context ctx) throws Exception {
        android.content.ContentResolver cr = ctx.getContentResolver();
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        JSONObject o = new JSONObject();
        int rm = am == null ? AudioManager.RINGER_MODE_NORMAL : am.getRingerMode();
        o.put("ringer", rm == AudioManager.RINGER_MODE_SILENT ? "silent" : rm == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "normal");
        o.put("autoRotate", Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 1);
        o.put("timeoutMs", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, -1));
        o.put("fontScale", Settings.System.getFloat(cr, Settings.System.FONT_SCALE, 1f));
        int mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
        o.put("adaptive", mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
        o.put("brightness", Math.round(Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 0) * 100f / 255f));
        o.put("airplane", Settings.Global.getInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0) == 1);
        return o;
    }

    private static View filterView;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    static JSONObject filter(Context ctx, JSONObject args) throws Exception {
        if (!Settings.canDrawOverlays(ctx)) throw new Exception("needsOverlay");
        final boolean on = args.optBoolean("on", true);
        final boolean full = args.optBoolean("full", true);
        final Context app = ctx.getApplicationContext();
        final String color = args.optString("color", "#000000");
        final int alpha = clamp(args.optInt("alpha", 30), 0, 100);
        final int argb = on ? (Math.round(alpha * 255f / 100f) << 24) | (android.graphics.Color.parseColor(color) & 0x00ffffff) : 0;
        MAIN.post(() -> {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            try {
                // Re-add every time: a second call changes colour, strength or coverage, not just the tint.
                if (filterView != null) { wm.removeView(filterView); filterView = null; }
                if (!on) return;
                filterView = new View(app);
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                WindowManager.LayoutParams lp;
                if (full) {
                    // The whole physical screen, system bars and cutout included.
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    wm.getDefaultDisplay().getRealMetrics(dm);
                    lp = new WindowManager.LayoutParams(dm.widthPixels, dm.heightPixels, type,
                            flags | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR, android.graphics.PixelFormat.TRANSLUCENT);
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                    if (Build.VERSION.SDK_INT >= 28) {
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                    }
                } else {
                    // Only the app content area; the status and navigation bars stay clear.
                    lp = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT, type, flags, android.graphics.PixelFormat.TRANSLUCENT);
                }
                filterView.setBackgroundColor(argb);
                wm.addView(filterView, lp);
            } catch (Exception ignored) { }
        });
        JSONObject o = new JSONObject().put("on", on).put("overlay", true);
        if (on) o.put("color", color).put("alpha", alpha).put("full", full);
        return o;
    }

    private static View tapView;
    private static final java.util.ArrayDeque<Long> tapTimes = new java.util.ArrayDeque<>();
    private static int tapTotal;

    static JSONObject taps(Context ctx, JSONObject args) throws Exception {
        if (!Settings.canDrawOverlays(ctx)) throw new Exception("needsOverlay");
        final boolean on = args.optBoolean("on", true);
        if (args.optBoolean("reset", false)) {
            synchronized (tapTimes) { tapTimes.clear(); tapTotal = 0; }
        }
        final Context app = ctx.getApplicationContext();
        MAIN.post(() -> {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            try {
                if (!on) {
                    if (tapView != null) { wm.removeView(tapView); tapView = null; }
                    return;
                }
                if (tapView != null) return;
                View v = new View(app);
                v.setOnTouchListener((vv, ev) -> {
                    if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                        synchronized (tapTimes) {
                            tapTimes.addLast(android.os.SystemClock.uptimeMillis());
                            while (tapTimes.size() > 3) tapTimes.removeFirst();
                            tapTotal++;
                        }
                    }
                    return true;
                });
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(dm);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        dm.widthPixels, dm.heightPixels, type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        android.graphics.PixelFormat.TRANSLUCENT);
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                tapView = v;
                wm.addView(v, lp);
            } catch (Exception ignored) { }
        });
        JSONObject o = new JSONObject();
        synchronized (tapTimes) {
            o.put("taps", tapTotal);
            o.put("recent", tapTimes.size());
            o.put("triple", tapTimes.size() == 3 && (tapTimes.peekLast() - tapTimes.peekFirst()) <= 1500);
        }
        return o;
    }

    private static View zoneView;

    static JSONObject zones(Context ctx, JSONObject args) throws Exception {
        final boolean lock = args.optBoolean("lock", false);
        if (!lock && !Settings.canDrawOverlays(ctx)) throw new Exception("needsOverlay");
        final boolean on = args.optBoolean("on", true);
        JSONArray list = args.optJSONArray("zones");
        final int n = on && list != null ? list.length() : 0;
        final String[] keys = new String[n];
        final float[][] rects = new float[n][];
        final JSONArray[] runs = new JSONArray[n];
        for (int i = 0; i < n; i++) {
            JSONObject z = list.getJSONObject(i);
            keys[i] = z.getString("key");
            runs[i] = z.optJSONArray("run");
            float x = (float) z.getDouble("x"), y = (float) z.getDouble("y");
            rects[i] = new float[]{ x, y, x + (float) z.getDouble("w"), y + (float) z.getDouble("h") };
        }
        final Context app = ctx.getApplicationContext();
        zoneRuns = on ? runs : null;
        MAIN.post(() -> {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            try {
                if (zoneView != null) { wm.removeView(zoneView); zoneView = null; }
                SceneActivity.zoneKeys = null;
                SceneActivity.zoneRects = null;
                if (!on) return;
                if (lock) {
                    SceneActivity.zoneRects = rects;
                    SceneActivity.zoneKeys = keys;
                    return;
                }
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(dm);
                final float w = dm.widthPixels, h = dm.heightPixels;
                View v = new View(app);
                v.setOnTouchListener((vv, ev) -> {
                    if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                        float fx = ev.getRawX() / w, fy = ev.getRawY() / h;
                        for (int i = 0; i < keys.length; i++) {
                            float[] r = rects[i];
                            if (fx >= r[0] && fx < r[2] && fy >= r[1] && fy < r[3]) { zoneHit(app, i, keys[i]); break; }
                        }
                    }
                    return true;
                });
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        dm.widthPixels, dm.heightPixels, type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        android.graphics.PixelFormat.TRANSLUCENT);
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                if (Build.VERSION.SDK_INT >= 28) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                }
                zoneView = v;
                wm.addView(v, lp);
            } catch (Exception ignored) { }
        });
        return new JSONObject().put("on", on).put("zones", n).put("lock", lock);
    }

    private static volatile JSONArray[] zoneRuns;

    /** A touch in zone i: its own run steps start on the device at once, then its key reaches control.events. */
    static void zoneHit(Context ctx, int i, String key) {
        JSONArray[] runs = zoneRuns;
        JSONArray steps = runs != null && i < runs.length ? runs[i] : null;
        if (steps != null && steps.length() > 0) {
            final Context app = ctx.getApplicationContext();
            Thread t = new Thread(() -> {
                try { Run.start(app, new JSONObject().put("steps", steps).put("repeat", 1)); }
                catch (Exception e) { ShellBridge.log("zone run " + e); }
            }, "ms-zone-run");
            t.setDaemon(true);
            t.start();
        }
        Events.push(key);
    }

    private static final Object AUDIO_LOCK = new Object();
    private static android.media.MediaPlayer player;
    private static boolean earpieceRouted;

    static JSONObject audio(Context ctx, JSONObject args) throws Exception {
        final boolean on = args.optBoolean("on", true);
        final Context app = ctx.getApplicationContext();
        synchronized (AUDIO_LOCK) {
            stopAudio(app);
            if (!on) return new JSONObject().put("on", false);
            byte[] bytes = Assets.bytes(app, args, "noAudio");
            String stream = args.optString("stream", "media");
            if (!"media".equals(stream) && !"alarm".equals(stream) && !"earpiece".equals(stream)) {
                throw new Exception("badStream");
            }
            final boolean ear = "earpiece".equals(stream);
            java.io.File file = new java.io.File(app.getCacheDir(), "ms-audio");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) { out.write(bytes); }
            android.media.AudioAttributes.Builder attrs = new android.media.AudioAttributes.Builder();
            if (ear) {
                attrs.setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH);
            } else {
                attrs.setUsage("alarm".equals(stream)
                        ? android.media.AudioAttributes.USAGE_ALARM
                        : android.media.AudioAttributes.USAGE_MEDIA);
            }
            final android.media.MediaPlayer mp = new android.media.MediaPlayer();
            try {
                mp.setAudioAttributes(attrs.build());
                mp.setDataSource(file.getAbsolutePath());
                mp.setLooping(args.optBoolean("loop", false));
                mp.prepare();
            } catch (Exception e) {
                mp.release();
                throw new Exception("badAudio");
            }
            if (ear) routeEarpiece(app);
            mp.setOnCompletionListener(done -> {
                synchronized (AUDIO_LOCK) {
                    if (player != done) return;
                    stopAudio(app);
                }
                Events.push("audio.end");
            });
            player = mp;
            mp.start();
            return new JSONObject().put("on", true).put("ms", mp.getDuration());
        }
    }

    private static void routeEarpiece(Context app) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        am.setSpeakerphoneOn(false);
        if (Build.VERSION.SDK_INT >= 31) {
            for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                if (d.getType() == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                    am.setCommunicationDevice(d);
                    break;
                }
            }
        }
        earpieceRouted = true;
    }

    private static void stopAudio(Context app) {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) { }
            player.release();
            player = null;
        }
        if (earpieceRouted) {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
            am.setMode(AudioManager.MODE_NORMAL);
            earpieceRouted = false;
        }
    }

    private static View imageView;
    private static android.graphics.drawable.Drawable imageAnim;

    static JSONObject image(Context ctx, JSONObject args) throws Exception {
        final boolean lock = args.optBoolean("lock", false);
        if (!lock && !Settings.canDrawOverlays(ctx)) throw new Exception("needsOverlay");
        final boolean on = args.optBoolean("on", true);
        final Context app = ctx.getApplicationContext();
        final String fit = args.optString("fit", "contain");
        android.graphics.Bitmap decoded = null;
        android.graphics.drawable.Drawable animated = null;
        if (on) {
            byte[] bytes = Assets.bytes(app, args, "noImage");
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    android.graphics.drawable.Drawable d = android.graphics.ImageDecoder.decodeDrawable(
                            android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)));
                    if (d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                        ((android.graphics.drawable.AnimatedImageDrawable) d)
                                .setRepeatCount(android.graphics.drawable.AnimatedImageDrawable.REPEAT_INFINITE);
                        animated = d;
                    }
                } catch (Exception ignored) { }
            }
            if (animated == null) {
                decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (decoded == null) throw new Exception("badImage");
            }
        }
        final android.graphics.Bitmap bmp = decoded;
        final android.graphics.drawable.Drawable anim = animated;
        final android.graphics.drawable.Drawable shown = SceneActivity.image;
        final boolean closeLock = shown != null && !(on && lock);
        if (on && lock) {
            SceneActivity.pending = null;
            SceneActivity.imageFit = fit;
            SceneActivity.image = anim != null ? anim : new android.graphics.drawable.BitmapDrawable(app.getResources(), bmp);
        } else if (closeLock) {
            SceneActivity.image = null;
        }
        MAIN.post(() -> {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            try {
                if (imageAnim != null && Build.VERSION.SDK_INT >= 28) {
                    ((android.graphics.drawable.AnimatedImageDrawable) imageAnim).stop();
                }
                imageAnim = null;
                if (imageView != null) { wm.removeView(imageView); imageView = null; }
                if (shown != null && shown != SceneActivity.image && Build.VERSION.SDK_INT >= 28
                        && shown instanceof android.graphics.drawable.AnimatedImageDrawable) {
                    ((android.graphics.drawable.AnimatedImageDrawable) shown).stop();
                }
                if (closeLock) closeScene(app);
                if (!on || lock) return;
                android.widget.ImageView iv = new android.widget.ImageView(app);
                if (anim != null && Build.VERSION.SDK_INT >= 28) {
                    iv.setImageDrawable(anim);
                    ((android.graphics.drawable.AnimatedImageDrawable) anim).start();
                    imageAnim = anim;
                } else {
                    iv.setImageBitmap(bmp);
                }
                iv.setScaleType("cover".equals(fit)
                        ? android.widget.ImageView.ScaleType.CENTER_CROP
                        : android.widget.ImageView.ScaleType.FIT_CENTER);
                iv.setBackgroundColor(0xff000000);
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(dm);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        dm.widthPixels, dm.heightPixels, type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                                | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR,
                        android.graphics.PixelFormat.TRANSLUCENT);
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                if (Build.VERSION.SDK_INT >= 28) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                }
                imageView = iv;
                wm.addView(iv, lp);
            } catch (Exception ignored) { }
        });
        if (on && lock) openScene(app);
        return new JSONObject().put("on", on).put("lock", lock);
    }

    static JSONObject rotation(Context ctx, JSONObject args) throws Exception {
        if (!Settings.System.canWrite(ctx)) {
            ctx.startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:" + ctx.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            throw new Exception("needsSettings");
        }
        String lock = args.getString("lock");
        android.content.ContentResolver cr = ctx.getContentResolver();
        if ("auto".equals(lock)) {
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1);
            return new JSONObject().put("autoRotate", true);
        }
        Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0);
        Settings.System.putInt(cr, Settings.System.USER_ROTATION, "landscape".equals(lock) ? Surface.ROTATION_90 : Surface.ROTATION_0);
        return new JSONObject().put("autoRotate", false).put("orientation", lock);
    }

    static JSONObject ringer(Context ctx, JSONObject args) throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        String mode = args.getString("mode");
        int want = "silent".equals(mode) ? AudioManager.RINGER_MODE_SILENT
                : "vibrate".equals(mode) ? AudioManager.RINGER_MODE_VIBRATE : AudioManager.RINGER_MODE_NORMAL;
        if (Build.VERSION.SDK_INT >= 23 && want != AudioManager.RINGER_MODE_NORMAL
                && nm != null && !nm.isNotificationPolicyAccessGranted()) {
            ctx.startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        try { am.setRingerMode(want); } catch (SecurityException ignored) { }
        int got = am.getRingerMode();
        return new JSONObject().put("ringer", got == AudioManager.RINGER_MODE_SILENT ? "silent"
                : got == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "normal");
    }

    static JSONObject dnd(Context ctx, JSONObject args) throws Exception {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        boolean granted = Build.VERSION.SDK_INT < 23 || (nm != null && nm.isNotificationPolicyAccessGranted());
        String f = args.getString("filter");
        if (!granted) {
            if (args.optBoolean("ask", false)) {
                ctx.startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return new JSONObject().put("filter", f).put("granted", false);
        }
        int v = "none".equals(f) ? NotificationManager.INTERRUPTION_FILTER_NONE
                : "alarms".equals(f) ? NotificationManager.INTERRUPTION_FILTER_ALARMS
                : "priority".equals(f) ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                : NotificationManager.INTERRUPTION_FILTER_ALL;
        nm.setInterruptionFilter(v);
        return new JSONObject().put("filter", f).put("granted", true);
    }

    static JSONObject media(Context ctx, JSONObject args) throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        String key = args.getString("key");
        int code;
        switch (key) {
            case "play":  code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; break;
            case "pause": code = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; break;
            case "next":  code = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; break;
            case "prev":  code = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
            case "stop":  code = android.view.KeyEvent.KEYCODE_MEDIA_STOP; break;
            default:      code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        }
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code));
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code));
        return new JSONObject().put("key", key);
    }

    static JSONObject lock(Context ctx, JSONObject args) throws Exception {
        android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        android.content.ComponentName admin = new android.content.ComponentName(ctx, AdminReceiver.class);
        boolean active = dpm != null && dpm.isAdminActive(admin);
        if (!active) {
            if (args.optBoolean("ask", false)) {
                ctx.startActivity(new Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return new JSONObject().put("locked", false).put("admin", false);
        }
        dpm.lockNow();
        return new JSONObject().put("locked", true).put("admin", true);
    }

    static JSONObject contacts(Context ctx, JSONObject args) throws Exception {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            openAppSettings(ctx);
            return new JSONObject().put("granted", false).put("count", 0).put("contacts", new JSONArray());
        }
        String q = args.optString("query", "");
        int limit = clamp(args.optInt("limit", 100), 1, 2000);
        JSONArray out = new JSONArray();
        android.database.Cursor c = ctx.getContentResolver().query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER },
                q.isEmpty() ? null : android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                q.isEmpty() ? null : new String[]{ "%" + q + "%" },
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");
        try {
            while (c != null && c.moveToNext() && out.length() < limit) {
                out.put(new JSONObject().put("name", c.getString(0)).put("number", c.getString(1)));
            }
        } finally { if (c != null) c.close(); }
        return new JSONObject().put("granted", true).put("count", out.length()).put("contacts", out);
    }

    static JSONObject calendar(Context ctx, JSONObject args) throws Exception {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            openAppSettings(ctx);
            return new JSONObject().put("granted", false).put("count", 0).put("events", new JSONArray());
        }
        int days = clamp(args.optInt("days", 7), 1, 365);
        long now = System.currentTimeMillis();
        long end = now + days * 86400000L;
        JSONArray out = new JSONArray();
        android.database.Cursor c = ctx.getContentResolver().query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                new String[]{ android.provider.CalendarContract.Events.TITLE,
                        android.provider.CalendarContract.Events.DTSTART,
                        android.provider.CalendarContract.Events.DTEND },
                android.provider.CalendarContract.Events.DTSTART + " BETWEEN ? AND ?",
                new String[]{ String.valueOf(now), String.valueOf(end) },
                android.provider.CalendarContract.Events.DTSTART + " ASC");
        try {
            while (c != null && c.moveToNext()) {
                out.put(new JSONObject().put("title", c.getString(0) == null ? "" : c.getString(0))
                        .put("begin", c.getLong(1)).put("end", c.getLong(2)));
            }
        } finally { if (c != null) c.close(); }
        return new JSONObject().put("granted", true).put("count", out.length()).put("events", out);
    }

    static JSONObject calendarAdd(Context ctx, JSONObject args) throws Exception {
        if (ctx.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new Exception("denied");
        String title = args.optString("title", "");
        if (title.isEmpty()) throw new Exception("title is required");
        long start = args.optLong("start", 0L);
        if (start <= 0) throw new Exception("start is required (epoch milliseconds)");
        int durationMin = clamp(args.optInt("durationMin", 60), 1, 60 * 24 * 365);
        long end = start + durationMin * 60000L;
        long calId = args.has("calendarId") ? args.optLong("calendarId", -1L) : primaryCalendarId(ctx);
        if (calId < 0) throw new Exception("no writable calendar on this device");
        android.content.ContentValues v = new android.content.ContentValues();
        v.put(android.provider.CalendarContract.Events.CALENDAR_ID, calId);
        v.put(android.provider.CalendarContract.Events.TITLE, title);
        v.put(android.provider.CalendarContract.Events.DTSTART, start);
        v.put(android.provider.CalendarContract.Events.DTEND, end);
        v.put(android.provider.CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().getID());
        android.net.Uri u = ctx.getContentResolver().insert(android.provider.CalendarContract.Events.CONTENT_URI, v);
        if (u == null || u.getLastPathSegment() == null) throw new Exception("the calendar provider refused the event");
        long eventId = Long.parseLong(u.getLastPathSegment());
        return new JSONObject().put("eventId", eventId).put("calendarId", calId).put("begin", start).put("end", end);
    }

    private static long primaryCalendarId(Context ctx) {
        android.database.Cursor c = ctx.getContentResolver().query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                new String[]{ android.provider.CalendarContract.Calendars._ID },
                android.provider.CalendarContract.Calendars.VISIBLE + "=1",
                null,
                android.provider.CalendarContract.Calendars.IS_PRIMARY + " DESC, " + android.provider.CalendarContract.Calendars._ID + " ASC");
        try { if (c != null && c.moveToNext()) return c.getLong(0); }
        finally { if (c != null) c.close(); }
        return -1L;
    }

    static JSONObject call(Context ctx, JSONObject args) throws Exception {
        android.net.Uri uri = android.net.Uri.parse("tel:" + android.net.Uri.encode(args.getString("number")));
        boolean direct = ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        try {
            ctx.startActivity(new Intent(direct ? Intent.ACTION_CALL : Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (SecurityException e) {
            ctx.startActivity(new Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            direct = false;
        }
        return new JSONObject().put("calling", true).put("direct", direct);
    }

    private static void openAppSettings(Context ctx) {
        ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + ctx.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    static JSONObject screenshot(Context ctx, JSONObject args) throws Exception {
        byte[] silent = A11yService.screenshotPng();
        if (silent != null) {
            return new JSONObject().put("granted", true)
                    .put("png", android.util.Base64.encodeToString(silent, android.util.Base64.NO_WRAP));
        }
        if (!ScreenCap.ready) {
            ctx.startActivity(new Intent(ctx, ProjectionActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return new JSONObject().put("granted", false);
        }
        byte[] png = ScreenCap.capture();
        return new JSONObject().put("granted", true)
                .put("png", android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP));
    }

    static JSONObject scene(Context ctx, JSONObject args) throws Exception {
        if (args.optBoolean("off", false)) {
            closeScene(ctx);
            return new JSONObject().put("shown", false);
        }
        SceneActivity.pending = android.util.Base64.decode(args.getString("data"), android.util.Base64.DEFAULT);
        SceneActivity.pendingFit = args.optString("fit", "cover");
        final android.graphics.drawable.Drawable shown = SceneActivity.image;
        SceneActivity.image = null;
        if (Build.VERSION.SDK_INT >= 28 && shown instanceof android.graphics.drawable.AnimatedImageDrawable) {
            MAIN.post(() -> ((android.graphics.drawable.AnimatedImageDrawable) shown).stop());
        }
        openScene(ctx);
        return new JSONObject().put("shown", true);
    }

    static void closeScene(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        SceneActivity a = SceneActivity.inst;
        if (a != null) a.finish();
        if (nm != null) nm.cancel(Notifier.idOf("ms-scene"));
    }

    static void openScene(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        Intent act = new Intent(ctx, SceneActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isInteractive()) {
            ctx.startActivity(act);
            return;
        }
        // Screen off: a full-screen-intent notification wakes the display and launches the activity over the
        // lock — the alarm/call path, the only reliable no-root wake on Android 15+.
        wakeScreen(ctx);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    "microspec.scene", "Scene", NotificationManager.IMPORTANCE_HIGH);
            ch.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
        int piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(ctx, 7, act, piFlags);
        android.app.Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(ctx, "microspec.scene")
                : new android.app.Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("microspec OS").setContentText("Scene")
                .setCategory(android.app.Notification.CATEGORY_CALL).setAutoCancel(true)
                .setFullScreenIntent(pi, true);
        if (Build.VERSION.SDK_INT < 26) b.setPriority(android.app.Notification.PRIORITY_HIGH);
        if (nm != null) nm.notify(Notifier.idOf("ms-scene"), b.build());
        if (Build.VERSION.SDK_INT >= 34 && nm != null && !nm.canUseFullScreenIntent()) {
            ctx.startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    android.net.Uri.parse("package:" + ctx.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    static void wakeScreen(Context ctx) {
        // A fully-off screen is not woken by a show-when-locked activity alone; a wake lock with
        // ACQUIRE_CAUSES_WAKEUP lights the display first.
        try {
            android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            android.os.PowerManager.WakeLock wl = pm.newWakeLock(
                    android.os.PowerManager.FULL_WAKE_LOCK | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | android.os.PowerManager.ON_AFTER_RELEASE, "microspec:scene");
            wl.acquire(5000);
        } catch (Exception ignored) { }
    }

    static JSONObject wake(Context ctx, JSONObject args) throws Exception {
        wakeScreen(ctx);
        return new JSONObject().put("woke", true);
    }

    static JSONObject run(Context ctx, JSONObject args) throws Exception {
        return Run.start(ctx, args);
    }

    static JSONObject click(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        String action = args.optString("action", "click");
        return new JSONObject().put("done", A11yService.act(args.getString("text"), action)).put("action", action);
    }

    static JSONObject scroll(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        return new JSONObject().put("done", A11yService.scroll("backward".equals(args.getString("dir"))));
    }

    static JSONObject notifs(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        JSONArray notes = A11yService.notes();
        return new JSONObject().put("count", notes.length()).put("notes", notes);
    }

    static JSONObject foreground(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        return A11yService.foreground();
    }

    static JSONObject record(Context ctx, JSONObject args) throws Exception {
        if (args.optBoolean("off", false)) {
            String path = RecordService.stop();
            JSONObject o = new JSONObject().put("recording", false);
            if (path != null) o.put("path", path);
            return o;
        }
        if (RecordService.running) return new JSONObject().put("recording", true);
        ctx.startActivity(new Intent(ctx, ProjectionActivity.class)
                .putExtra("for", "rec").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return new JSONObject().put("recording", false);
    }

    static JSONObject access(Context ctx, JSONObject args) throws Exception {
        boolean enabled = A11yService.instance != null;
        if (!enabled && args.optBoolean("ask", false)) {
            ctx.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        return new JSONObject().put("enabled", enabled);
    }

    static JSONObject nav(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        return new JSONObject().put("done", A11yService.nav(args.getString("action")));
    }

    static JSONObject tap(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        int x = args.getInt("x"), y = args.getInt("y");
        return new JSONObject().put("done", A11yService.gesture(x, y, x, y, 1));
    }

    static JSONObject swipe(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        int ms = clamp(args.optInt("ms", 250), 1, 10000);
        return new JSONObject().put("done", A11yService.gesture(
                args.getInt("x1"), args.getInt("y1"), args.getInt("x2"), args.getInt("y2"), ms));
    }

    static JSONObject type(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        return new JSONObject().put("done", A11yService.setText(args.getString("text")));
    }

    static JSONObject screen(JSONObject args) throws Exception {
        if (A11yService.instance == null) throw new Exception("needsAccess");
        JSONArray nodes = A11yService.tree();
        return new JSONObject().put("count", nodes.length()).put("nodes", nodes);
    }

    private static int streamOf(String name) {
        switch (name) {
            case "ring": return AudioManager.STREAM_RING;
            case "alarm": return AudioManager.STREAM_ALARM;
            case "notification": return AudioManager.STREAM_NOTIFICATION;
            case "call": return AudioManager.STREAM_VOICE_CALL;
            case "system": return AudioManager.STREAM_SYSTEM;
            default: return AudioManager.STREAM_MUSIC;
        }
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }
}
