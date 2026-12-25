package apk.microspec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.MediaMetadata;
import android.os.Build;
import android.os.IBinder;

/**
 * The media session a WebView does not have.
 *
 * browser-compat-data records `api.MediaSession` as webview_android:false for EVERY member
 * (crbug 40611412), so a farm audio app inside our shell has no metadata, no playbackState, no action
 * handlers and no notification — while the identical page in Chrome has all four. That is not only a
 * missing lock screen: a player with no session is a process Android is free to classify as cached, a
 * cached process is frozen (Cached Apps Freezer), and a frozen process runs no reconnect timer. "The
 * stream died while I was in another app and never came back" is that sentence, end to end.
 *
 * So this is the polyfill's Android half: one framework MediaSession, one MediaStyle notification, and the
 * foreground service that carries it. `media.show` posts and updates it, `media.hide` takes it down, and
 * every press — lock screen, notification button, headset — comes back out through {@link #sink} as one
 * `media.command` frame. No AndroidX, no media3: MediaSession and Notification.MediaStyle are both
 * framework API 21, and the shell's whole size argument is that it takes no dependencies.
 *
 * What this deliberately does NOT do is request audio focus. Chromium's own AudioFocusDelegate already
 * requests it for HTML media with USAGE_MEDIA, and a second owner in the same process would mean two
 * things answering one interruption. The page owns playback; this owns the session that describes it.
 */
public class MediaService extends Service {

    /** A LOW channel, separate from Notifier's: a player that is simply playing must never make a sound. */
    static final String CHANNEL = "microspec.media";
    private static final String NOTE_ID = "media";

    static final String ACTION_CMD = "apk.microspec.MEDIA_CMD";
    static final String EXTRA_CMD = "cmd";

    static volatile boolean running = false;

    /**
     * The LIVE service, or null. This exists so an update never re-enters the service-start path: from
     * Android 12 a foreground service may not be STARTED from the background, and the reconnect path does
     * exactly that — a stream drops while the phone is in a pocket, the page rebuilds its element and
     * re-announces what is playing. Starting is only ever the first call, from a tap; every later
     * media.show reaches the running instance directly and updates its own notification, which is the
     * documented way to change a foreground notification and is not a start at all.
     */
    static volatile MediaService instance = null;

    /** Set by ShellBridge while a page is subscribed to media.command; null when nobody is listening. */
    static volatile CommandSink sink = null;

    interface CommandSink { void onCommand(String command); }

    private MediaSession session;
    private Bitmap artwork;
    private String title = "", artist = "", album = "";
    private boolean playing = false, hasPrev = false, hasNext = false;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    /** A later media.show on a service that is already up: same state, but notify() rather than a start. */
    void update(Intent intent) {
        read(intent);
        ensureSession();
        publish(false);
    }

    private void read(Intent intent) {
        if (intent == null) return;
        if (!title.equals(intent.getStringExtra("title")) || !artist.equals(str(intent.getStringExtra("artist")))) artwork = null;
        if (intent.hasExtra("artwork")) artwork = decodeArtwork(intent.getStringExtra("artwork"));
        title = String.valueOf(intent.getStringExtra("title"));
        artist = str(intent.getStringExtra("artist"));
        album = str(intent.getStringExtra("album"));
        playing = intent.getBooleanExtra("playing", true);
        hasPrev = intent.getBooleanExtra("prev", false);
        hasNext = intent.getBooleanExtra("next", false);
    }

    private static Bitmap decodeArtwork(String data) {
        try {
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth != 384 || bounds.outHeight != 384 || !"image/jpeg".equals(bounds.outMimeType)) return null;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CMD.equals(intent.getAction())) {
            // A button press. It does NOT change our own state: the page owns playback, so the state
            // arrives back through the next media.show. Guessing here is how a notification and an app
            // end up disagreeing about whether sound is coming out.
            deliver(intent.getStringExtra(EXTRA_CMD));
            return START_NOT_STICKY;
        }
        read(intent);
        ensureSession();
        // startForeground() has five seconds to follow a startForegroundService(), so it goes first.
        publish(true);
        running = true;
        // NOT sticky: a restart with no page behind it would post a player that controls nothing.
        return START_NOT_STICKY;
    }

    private static String str(String s) { return s == null ? "" : s; }

    private void deliver(String cmd) {
        if (cmd == null || cmd.isEmpty()) return;
        CommandSink s = sink;
        if (s != null) s.onCommand(cmd);
        // `stop` is the user dismissing the player, not a transport press: the page is told, and then the
        // notification goes away for real. Leaving it up would be a player nobody can get rid of.
        if ("stop".equals(cmd)) stopSelf();
    }

    private void ensureSession() {
        if (session != null) return;
        session = new MediaSession(this, "microspec");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { deliver("play"); }
            @Override public void onPause() { deliver("pause"); }
            @Override public void onStop() { deliver("stop"); }
            @Override public void onSkipToNext() { deliver("next"); }
            @Override public void onSkipToPrevious() { deliver("prev"); }
        });
        session.setActive(true);
    }

    private void publish(boolean start) {
        ensureChannel(this);

        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                // A live stream has no length. -1 is the documented "unknown", and System UI draws no
                // scrubber for it; 0 would draw a progress bar frozen at the start, which reads as broken.
                .putLong(MediaMetadata.METADATA_KEY_DURATION, -1L);
        if (artwork != null) metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork);
        session.setMetadata(metadata.build());

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP;
        if (hasPrev) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (hasNext) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                // PLAYBACK_POSITION_UNKNOWN, again because this is live: a real position would have to be
                // read from the page every second across the bridge to stay honest, and it buys nothing.
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, playing ? 1f : 0f)
                .build());

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        if (artwork != null) b.setLargeIcon(artwork);
        b.setContentTitle(title)
         .setContentText(artist)
         .setSmallIcon(playing ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause)
         .setOngoing(playing)
         .setCategory(Notification.CATEGORY_TRANSPORT)
         // The lock screen is the whole point: a player hidden behind "sensitive content" is a player the
         // user cannot reach without unlocking, which is worse than no notification at all.
         .setVisibility(Notification.VISIBILITY_PUBLIC)
         .setContentIntent(Notifier.openApp(this))
         .setDeleteIntent(command("stop"));

        // Order matters: the compact view indexes INTO this list, so the play/pause action has to know
        // whether a prev button was added before it.
        int compact = 0;
        if (hasPrev) { b.addAction(action(android.R.drawable.ic_media_previous, "Previous", "prev")); compact = 1; }
        b.addAction(playing
                ? action(android.R.drawable.ic_media_pause, "Pause", "pause")
                : action(android.R.drawable.ic_media_play, "Play", "play"));
        if (hasNext) b.addAction(action(android.R.drawable.ic_media_next, "Next", "next"));

        Notification.MediaStyle style = new Notification.MediaStyle().setMediaSession(session.getSessionToken());
        style.setShowActionsInCompactView(compact);
        b.setStyle(style);

        // A start MUST go through startForeground (the five-second contract); an update to a foreground
        // notification is a plain notify() on the same id, and is not a service start at all.
        Notification n = b.build();
        if (start) startForeground(Notifier.idOf(NOTE_ID), n);
        else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(Notifier.idOf(NOTE_ID), n);
        }
    }

    private Notification.Action action(int icon, String label, String cmd) {
        if (Build.VERSION.SDK_INT >= 23) {
            return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, command(cmd)).build();
        }
        return new Notification.Action.Builder(icon, label, command(cmd)).build();
    }

    private PendingIntent command(String cmd) {
        Intent i = new Intent(this, MediaService.class).setAction(ACTION_CMD).putExtra(EXTRA_CMD, cmd);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        // A distinct request code per command: FLAG_UPDATE_CURRENT matches on everything BUT the extras,
        // so one code would make every button carry whichever extras were written last.
        return PendingIntent.getService(this, cmd.hashCode() & 0x7fffffff, i, flags);
    }

    /** IMPORTANCE_LOW: it belongs in the shade and on the lock screen, and it never buzzes for a track. */
    static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("What is playing right now");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        if (session != null) { try { session.setActive(false); session.release(); } catch (Exception ignored) { } }
        session = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
