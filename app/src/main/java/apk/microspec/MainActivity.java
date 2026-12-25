package apk.microspec;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private View fsView;                                  // the element-fullscreen overlay, when one is up
    private WebChromeClient.CustomViewCallback fsCb;
    private boolean keepSystemBars;

    // Immersive sticky sails away whenever focus does; reapplying on focus is the documented dance.
    private void applyImmersive() {
        if (keepSystemBars) return;
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }


    private static final int REQ_MEDIA = 1001;   // camera / microphone, for a pending PermissionRequest
    private static final int REQ_GEO   = 1002;   // location, for a pending geolocation prompt
    private static final int REQ_FILE  = 2001;   // <input type="file">
    private static final int REQ_TREE  = 2002;   // the folder the user grants to files.*
    private static final int REQ_GRANT = 1003;   // an explicit request from the bridge

    private WebView web;

    // A stock WebView DENIES everything that arrives through these callbacks, so each pending request is
    // parked here while the OS asks the user, then answered in onRequestPermissionsResult.
    private PermissionRequest pendingMedia;
    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private ValueCallback<Uri[]> pendingFiles;
    private GrantCallback pendingGrant;
    private TreeCallback pendingTree;

    /** Answered once Android has asked, so the page learns the real outcome rather than a guess. */
    interface GrantCallback { void onResult(boolean granted); }
    interface TreeCallback { void onResult(Uri tree); }   // null = the user backed out

    /**
     * Only a DANGEROUS permission can be requested at runtime. Asking for a normal one — or for a
     * permission this build does not declare at all, such as BLUETOOTH past its maxSdkVersion — is
     * answered with an instant silent denial, which is exactly how bridge 7 broke notifications and
     * ble.state: it read that refusal as the user saying no, and no dialog ever appeared to change it.
     */
    private boolean isDangerous(String permission) {
        try {
            android.content.pm.PermissionInfo pi = getPackageManager().getPermissionInfo(permission, 0);
            int level = Build.VERSION.SDK_INT >= 28
                    ? pi.getProtection()
                    : (pi.protectionLevel & android.content.pm.PermissionInfo.PROTECTION_MASK_BASE);
            return level == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS;
        } catch (Exception e) {
            return false;   // unknown to this device: there is nothing to ask for
        }
    }

    /** Every Android permission the catalogue mentions, and whether this app holds it — so a tile can
     *  show full / partial / none instead of claiming green because the bridge carries the capability. */
    java.util.Map<String, Boolean> permissionReport() {
        java.util.Map<String, Boolean> out = new java.util.LinkedHashMap<>();
        for (String action : Catalogue.ACTIONS) {
            for (String p : Catalogue.androidOf(action)) {
                out.put(p.substring(p.lastIndexOf('.') + 1), has(p));
            }
        }
        return out;
    }

    /** Ask for SEVERAL at once — one dialog sequence, not one per permission. Already-held ones are
     *  filtered out first, so a fully-granted action never flashes anything at the user. */
    void grantPermissions(String[] permissions, GrantCallback cb) {
        java.util.List<String> missing = new ArrayList<>();
        for (String p : permissions) if (!has(p) && isDangerous(p)) missing.add(p);
        if (missing.isEmpty()) { cb.onResult(true); return; }
        if (pendingGrant != null) pendingGrant.onResult(false);
        pendingGrant = cb;
        requestPermissions(missing.toArray(new String[0]), REQ_GRANT);
    }

    /** Ask for one runtime permission. Already-held is answered immediately, without a dialog flash. */
    void grantPermission(String permission, GrantCallback cb) {
        String full = "android.permission." + permission;
        if (has(full)) { cb.onResult(true); return; }
        if (pendingGrant != null) pendingGrant.onResult(false);   // a second ask supersedes an unanswered one
        pendingGrant = cb;
        requestPermissions(new String[]{ full }, REQ_GRANT);
    }

    /**
     * Let the user hand over a folder. This is the whole storage permission model: no declaration, no
     * dialog we author, no all-files access — they pick a subtree and we take a grant that outlives the
     * process. The intent is built here rather than in the bridge because this class is shared with the
     * lite flavour, which must not link anything the bridge owns.
     */
    void pickTree(TreeCallback cb) {
        if (pendingTree != null) pendingTree.onResult(null);
        pendingTree = cb;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            pendingTree = null;
            cb.onResult(null);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String url = readStartUrl();
        if (url == null || url.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("No start URL configured.");
            tv.setPadding(48, 48, 48, 48);
            setContentView(tv);
            return;
        }

        String startPath = Uri.parse(url).getPath();
        keepSystemBars = "/fonoteka/".equals(startPath) || "/fonoteka".equals(startPath);
        web = new WebView(this);
        web.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(false); // target=_blank loads in-place; no onCreateWindow needed
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setGeolocationEnabled(true);
        // The shell only ever loads https pages; local file/content access buys nothing and widens the
        // surface of a shell that can be pointed at an arbitrary URL.
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        // A foreground service raises the HOST process; the WebView renderer is a separate process with its
        // own priority, and by default that priority is WAIVED the moment the WebView stops being visible.
        // For a player that is exactly the wrong moment: the service keeps us out of the cached bucket while
        // the renderer — which owns the audio element and every reconnect timer — is offered up for reclaim
        // anyway. Asking for IMPORTANT with waivedWhenNotVisible=false is a policy HINT, not a promise, so
        // onRenderProcessGone below still has to exist.
        if (Build.VERSION.SDK_INT >= 26) {
            web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }

        web.addJavascriptInterface(new DownloadBridge(), "__msDownload");
        web.setDownloadListener(this::startDownload);

        // The shell bridge. In the `lite` flavour this class is a no-op that does not even compile the
        // interface in — which is why the safety is a build fact rather than a flag someone can flip.
        String cfg = readAsset("bridge.json");
        ShellBridge.install(this, web, jsonField(cfg, "origin"), jsonField(cfg, "capabilities"));

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                grantMedia(request);            // getUserMedia — camera / microphone
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                grantGeolocation(origin, cb);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                return openFileChooser(cb, params);
            }

            // Element fullscreen (vydyvo's show, the video player). Without this pair the Fullscreen API
            // silently reports unsupported in a WebView — the page's requestFullscreen never resolves. The
            // fullscreen content arrives as a VIEW laid over the decor; the screen is held awake for the
            // show's whole life, released with it.
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fsView != null) { callback.onCustomViewHidden(); return; }
                fsView = view;
                fsCb = callback;
                FrameLayout decor = (FrameLayout) getWindow().getDecorView();
                decor.addView(view, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                applyImmersive();
            }

            @Override
            public void onHideCustomView() {
                if (fsView == null) return;
                FrameLayout decor = (FrameLayout) getWindow().getDecorView();
                decor.removeView(fsView);
                fsView = null;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (fsCb != null) { fsCb.onCustomViewHidden(); fsCb = null; }
                applyImmersive();
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl()); // API 24+ overload; minSdk 24 so it's always used
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                // EVERY navigation, never once at startup: a page can navigate itself off our origin,
                // and the bridge must not travel with it.
                ShellBridge.onPageStarted(view, url);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // The renderer died — crashed, or reclaimed while we were in the background. Returning
                // false lets the system kill the whole app, which for a player means the notification
                // outlives the page that owns it. Rebuilding is the only honest answer, and the WebView
                // whose renderer is gone can never be reused: it must be destroyed and replaced.
                if (view != web) return false;
                ShellBridge.onDestroy(view);
                ViewGroup parent = (ViewGroup) view.getParent();
                if (parent != null) parent.removeView(view);
                view.destroy();
                web = null;
                recreate();
                return true;
            }
        });

        // The root holds two layers: the engine's view FIRST (the `godot` flavour adds it there when a page
        // starts a project; a no-op elsewhere) and the WebView over it. With an engine present the WebView is
        // transparent so the page's chrome sits on the engine's picture; without one it paints as before.
        FrameLayout root = new FrameLayout(this);
        GodotLayer.attach(this, root);
        MeshLayer.attach(this, root);
        if (GodotLayer.PRESENT) web.setBackgroundColor(0);
        root.addView(web);
        setContentView(root);

        // The farm went fullscreen (2026-09-02): the shell hides the system bars the way the WebAPK
        // manifests do — immersive sticky, into the cutout on 28+. The runtime's own battery indicator
        // replaces the one reading the status bar carried (it shows whenever the shell is present).
        applyImmersive();

        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) web.loadUrl(url);

        // A share that COLD-STARTS the app (Telegram → the share sheet → us) arrives as this Activity's
        // launch intent. The page has not loaded yet, so the full bridge HOLDS it until the page subscribes;
        // lite's is a no-op. A no-op in lite, and harmless for any non-SEND launch.
        ShellBridge.onShareIntent(this, getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // A share into an already-running app. The subscription is live, so the bridge forwards it at once.
        ShellBridge.onShareIntent(this, intent);
    }

    // ---- camera / microphone -------------------------------------------------

    /** Grant only the web resources whose Android permission we actually hold; ask for the rest. */
    private void grantMedia(PermissionRequest request) {
        List<String> need = new ArrayList<>();
        for (String res : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) && !has(android.Manifest.permission.CAMERA)) {
                need.add(android.Manifest.permission.CAMERA);
            } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && !has(android.Manifest.permission.RECORD_AUDIO)) {
                need.add(android.Manifest.permission.RECORD_AUDIO);
            }
        }
        if (need.isEmpty()) { request.grant(request.getResources()); return; }
        if (pendingMedia != null) pendingMedia.deny();   // a second prompt supersedes an unanswered one
        pendingMedia = request;
        requestPermissions(need.toArray(new String[0]), REQ_MEDIA);
    }

    /** Answer the parked PermissionRequest with whatever the user just granted. */
    private void resolveMedia() {
        PermissionRequest req = pendingMedia;
        pendingMedia = null;
        if (req == null) return;
        List<String> ok = new ArrayList<>();
        for (String res : req.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) && has(android.Manifest.permission.CAMERA)) ok.add(res);
            else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && has(android.Manifest.permission.RECORD_AUDIO)) ok.add(res);
        }
        if (ok.isEmpty()) req.deny(); else req.grant(ok.toArray(new String[0]));
    }

    // ---- geolocation ---------------------------------------------------------

    private void grantGeolocation(String origin, GeolocationPermissions.Callback cb) {
        if (has(android.Manifest.permission.ACCESS_FINE_LOCATION) || has(android.Manifest.permission.ACCESS_COARSE_LOCATION)) {
            cb.invoke(origin, true, false);   // never "retain": the page asks again, we re-check the OS state
            return;
        }
        if (pendingGeoCallback != null) pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
        pendingGeoOrigin = origin;
        pendingGeoCallback = cb;
        requestPermissions(new String[]{
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
        }, REQ_GEO);
    }

    private void resolveGeolocation() {
        GeolocationPermissions.Callback cb = pendingGeoCallback;
        String origin = pendingGeoOrigin;
        pendingGeoCallback = null;
        pendingGeoOrigin = null;
        if (cb == null) return;
        boolean ok = has(android.Manifest.permission.ACCESS_FINE_LOCATION) || has(android.Manifest.permission.ACCESS_COARSE_LOCATION);
        cb.invoke(origin, ok, false);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_MEDIA) resolveMedia();
        else if (code == REQ_GEO) resolveGeolocation();
        else if (code == REQ_GRANT) {
            GrantCallback cb = pendingGrant;
            pendingGrant = null;
            boolean all = results.length > 0;
            for (int r : results) if (r != PackageManager.PERMISSION_GRANTED) all = false;
            if (cb != null) cb.onResult(all);
        }
        // the engine asks for its own (the camera, through Godot's CameraServer) with its own request codes
        else GodotLayer.onRequestPermissionsResult(code, perms, results);
    }

    // ---- the engine's lifecycle (a no-op outside the `godot` flavour) ----------------------------------

    @Override protected void onStart() { super.onStart(); GodotLayer.onStart(); MeshLayer.onStart(); }
    @Override protected void onResume() { super.onResume(); GodotLayer.onResume(); MeshLayer.onResume(); }
    @Override protected void onPause() { GodotLayer.onPause(); MeshLayer.onPause(); super.onPause(); }
    @Override protected void onStop() { GodotLayer.onStop(); MeshLayer.onStop(); super.onStop(); }
    @Override protected void onDestroy() { ShellBridge.onDestroy(web); GodotLayer.onDestroy(); MeshLayer.onDestroy(); super.onDestroy(); }

    /** A FILE the engine rendered for a save — streamed into Downloads (a still at the sensor's size is tens of
     *  megabytes; it never becomes a string or a byte array in memory). */
    void saveFile(String name, String mime, File file) throws Exception {
        String safe = (name == null || name.trim().isEmpty()) ? "download" : name.replaceAll("[/\\\\]", "_");
        java.io.InputStream in = new java.io.FileInputStream(file);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                if (mime != null && !mime.isEmpty()) v.put(MediaStore.Downloads.MIME_TYPE, mime);
                v.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new Exception("no download uri");
                OutputStream os = getContentResolver().openOutputStream(uri);
                try { byte[] buf = new byte[1 << 16]; int n; while ((n = in.read(buf)) > 0) os.write(buf, 0, n); } finally { os.close(); }
                v.clear(); v.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(uri, v, null, null);
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null) throw new Exception("no external dir");
                dir.mkdirs();
                FileOutputStream os = new FileOutputStream(new File(dir, safe));
                try { byte[] buf = new byte[1 << 16]; int n; while ((n = in.read(buf)) > 0) os.write(buf, 0, n); } finally { os.close(); }
            }
        } finally { in.close(); }
        toast("Saved " + safe);
    }

    /** Bytes the engine rendered for a save (godot.save) — the same Downloads path every save in the shell takes. */
    void saveBytes(String name, String mime, byte[] bytes) {
        try {
            String safe = (name == null || name.trim().isEmpty()) ? "download" : name.replaceAll("[/\\\\]", "_");
            if (Build.VERSION.SDK_INT >= 29) writeToDownloads(safe, mime, bytes);
            else writeToAppDir(safe, bytes);
            toast("Saved " + safe);
        } catch (Exception e) {
            toast("Save failed");
        }
    }

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // ---- <input type="file"> -------------------------------------------------

    private boolean openFileChooser(ValueCallback<Uri[]> cb, WebChromeClient.FileChooserParams params) {
        // Never drop a callback on the floor: an unanswered one leaves the input permanently dead.
        if (pendingFiles != null) pendingFiles.onReceiveValue(null);
        pendingFiles = cb;
        try {
            startActivityForResult(params.createIntent(), REQ_FILE);
            return true;
        } catch (Exception e) {
            pendingFiles = null;
            cb.onReceiveValue(null);
            return false;
        }
    }

    @Override
    protected void onActivityResult(int code, int resultCode, Intent data) {
        super.onActivityResult(code, resultCode, data);
        if (code == REQ_TREE) {
            TreeCallback tcb = pendingTree;
            pendingTree = null;
            Uri tree = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            if (tree != null) {
                // Without this the grant dies with the process and the folder must be picked again on
                // every launch — which is the difference between a file manager and a file chooser.
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) { }
            }
            if (tcb != null) tcb.onResult(tree);
            return;
        }
        if (code != REQ_FILE) { GodotLayer.onActivityResult(code, resultCode, data); return; }
        ValueCallback<Uri[]> cb = pendingFiles;
        pendingFiles = null;
        if (cb != null) cb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
    }

    // ---- downloads -----------------------------------------------------------

    /** http(s) downloads: hand them to the system DownloadManager, cookies and UA included. */
    private void startDownload(String url, String userAgent, String contentDisposition, String mime, long size) {
        String scheme = Uri.parse(url).getScheme();
        String name = URLUtil.guessFileName(url, contentDisposition, mime);
        if (scheme == null || !(scheme.equals("http") || scheme.equals("https"))) {
            // DownloadManager cannot fetch blob:/data:, but the PAGE can — it owns the object URL. Read it
            // there and hand the bytes back. This is what makes a plain <a download> work in the shell at
            // all, for any app and any site, with no cooperation from the page's own code.
            saveViaPage(url, name);
            return;
        }
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setMimeType(mime);
            req.addRequestHeader("User-Agent", userAgent);
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null) req.addRequestHeader("Cookie", cookie);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            // Public Downloads needs no permission from API 29 (scoped storage); below that, stay in our
            // own external dir rather than declare WRITE_EXTERNAL_STORAGE for the sake of Android 7–9.
            if (Build.VERSION.SDK_INT >= 29) req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            else req.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, name);
            ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(req);
            toast("Downloading " + name);
        } catch (Exception e) {
            toast("Download failed");
        }
    }

    /**
     * Read a blob:/data: URL inside the page (which is the only context that can) and hand the bytes back
     * through the save bridge. The download attribute of the anchor that triggered it wins over a guessed
     * name when we can find it.
     */
    private void saveViaPage(String url, String fallbackName) {
        String js =
            "(function(){try{" +
            "var u=" + jsQuote(url) + ";" +
            "var a=document.querySelector('a[download][href=\"'+u+'\"]');" +
            "var n=(a&&a.getAttribute('download'))||" + jsQuote(fallbackName) + ";" +
            "fetch(u).then(function(r){return r.blob()}).then(function(b){return new Promise(function(res,rej){" +
            "var f=new FileReader();f.onload=function(){res(f.result)};f.onerror=rej;f.readAsDataURL(b)})})" +
            ".then(function(d){var c=d.indexOf(',');var s=d.slice(5,d.indexOf(';'));" +
            "__msDownload.save(n,s,d.slice(c+1))})" +
            ".catch(function(e){__msDownload.fail(String(e&&e.message||e))});" +
            "}catch(e){__msDownload.fail(String(e))}})()";
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
    }

    /** Quote a Java string as a JS string literal — the URL is attacker-shaped, so never interpolate it raw. */
    private static String jsQuote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c < 0x20 || c == ' ' || c == ' ') b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /**
     * The JS-reachable half, and deliberately the narrowest possible: it grants the page nothing it does not
     * already have in a browser via <a download> — no system access of any kind. Note it does NOT install
     * anything: a saved .apk lands in Downloads and the user installs it from Files, deliberately, rather
     * than the shell holding REQUEST_INSTALL_PACKAGES so any page could offer an install.
     */
    private class DownloadBridge {
        @JavascriptInterface
        public void fail(String reason) {
            toast("Save failed: " + reason);
        }

        @JavascriptInterface
        public boolean save(String name, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                String safe = (name == null || name.trim().isEmpty()) ? "download" : name.replaceAll("[/\\\\]", "_");
                if (Build.VERSION.SDK_INT >= 29) writeToDownloads(safe, mime, bytes);
                else writeToAppDir(safe, bytes);
                toast("Saved " + safe);
                return true;
            } catch (Exception e) {
                toast("Save failed");
                return false;
            }
        }
    }

    private void writeToDownloads(String name, String mime, byte[] bytes) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        if (mime != null && !mime.isEmpty()) v.put(MediaStore.Downloads.MIME_TYPE, mime);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("no download uri");
        OutputStream os = getContentResolver().openOutputStream(uri);
        try { os.write(bytes); } finally { os.close(); }
        v.clear();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        getContentResolver().update(uri, v, null, null);
    }

    private void writeToAppDir(String name, byte[] bytes) throws Exception {
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) throw new Exception("no external dir");
        dir.mkdirs();
        FileOutputStream os = new FileOutputStream(new File(dir, name));
        try { os.write(bytes); } finally { os.close(); }
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    // ---- navigation ----------------------------------------------------------

    /** true = we handled it (external app); false = let the WebView load it. */
    private boolean handleUrl(Uri uri) {
        String scheme = uri.getScheme();
        if (scheme == null) return false;
        scheme = scheme.toLowerCase();
        if (scheme.equals("http") || scheme.equals("https")) return false; // site's own nav
        try {
            if (scheme.equals("intent")) {
                startActivity(Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME));
            } else { // mailto:, tel:, sms:, geo:, market:, whatsapp:, ...
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            }
        } catch (Exception ignored) {
            // No app to handle it -> swallow instead of crashing.
        }
        return true;
    }

    /** One flat string field out of a small, self-written JSON asset — no parser, no dependency. */
    private static String jsonField(String json, String key) {
        if (json == null) return "";
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) return "";
        int colon = json.indexOf(':', k + needle.length());
        if (colon < 0) return "";
        int open = json.indexOf('"', colon);
        if (open < 0) return "";
        int close = json.indexOf('"', open + 1);
        return close < 0 ? "" : json.substring(open + 1, close);
    }

    private String readAsset(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            BufferedReader r = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString().trim();
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    private String readStartUrl() {
        InputStream in = null;
        try {
            in = getAssets().open("start_url.txt");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString().trim();
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onBackPressed() {
        if (GodotLayer.onBackPressed()) return;   // the engine took it (never, today: it only observes)
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed(); // finishes the Activity when history is empty
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (web != null) web.saveState(outState);
    }
}
