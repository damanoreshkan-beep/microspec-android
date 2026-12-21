package apk.microspec;

import android.app.Activity;
import android.webkit.WebView;

/**
 * lite: there is no bridge, and this file is the reason that is a BUILD fact rather than a runtime flag.
 *
 * apkforge turns any URL into an APK. A @JavascriptInterface that exposes notifications, alarms and
 * radios to whatever page happens to load is a hole with our signature on it, and a flag that can be
 * flipped is a flag that eventually gets flipped by accident. So the lite flavour does not COMPILE the
 * bridge: the class exists to satisfy MainActivity's one call site, and does nothing.
 */
final class ShellBridge {
    static void install(Activity activity, WebView web, String allowedOrigin, String capabilities) {
        // Intentionally empty. See src/full/ for the real one.
    }

    static void onPageStarted(WebView view, String url) {
        // Intentionally empty.
    }

    static void onDestroy(WebView view) { }

    static void onShareIntent(android.content.Context ctx, android.content.Intent intent) {
        // Intentionally empty: lite declares no share aliases, so it never receives an ACTION_SEND.
    }
}
