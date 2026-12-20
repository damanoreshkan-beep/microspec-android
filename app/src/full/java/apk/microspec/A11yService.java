package apk.microspec;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** The accessibility service behind control.access/nav/tap/swipe/type/screen. It also forwards the volume
 *  keys into the trigger queue (vol+ / vol-) so a combo can fire even on the lock screen. It never consumes
 *  the keys, so volume still works. */
public class A11yService extends AccessibilityService {
    static volatile A11yService instance;
    private static final ArrayDeque<JSONObject> NOTES = new ArrayDeque<>();
    private static volatile String fgPkg = "";
    private static volatile String fgCls = "";

    @Override public void onServiceConnected() { instance = this; }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence p = event.getPackageName(), c = event.getClassName();
            if (p != null) fgPkg = p.toString();
            if (c != null) fgCls = c.toString();
        } else if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            try {
                CharSequence p = event.getPackageName();
                String title = "", text = "";
                if (event.getParcelableData() instanceof Notification) {
                    Notification n = (Notification) event.getParcelableData();
                    if (n.extras != null) {
                        CharSequence t = n.extras.getCharSequence(Notification.EXTRA_TITLE);
                        CharSequence x = n.extras.getCharSequence(Notification.EXTRA_TEXT);
                        if (t != null) title = t.toString();
                        if (x != null) text = x.toString();
                    }
                }
                if (title.isEmpty() && text.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (CharSequence cs : event.getText()) sb.append(cs).append(' ');
                    text = sb.toString().trim();
                }
                JSONObject o = new JSONObject().put("pkg", p == null ? "" : p.toString())
                        .put("title", title).put("text", text).put("ts", System.currentTimeMillis());
                synchronized (NOTES) {
                    NOTES.addLast(o);
                    while (NOTES.size() > 50) NOTES.removeFirst();
                }
            } catch (Exception ignored) { }
        }
    }

    @Override public void onInterrupt() { }

    static boolean click(String query) { return act(query, "click"); }

    /** Perform one AccessibilityNodeInfo action on the first node whose text or description contains the
     *  query. click/longclick walk up to the nearest ancestor that supports the gesture; the rest act on the
     *  matched node directly. This is the one primitive over the service's node-action surface. */
    static boolean act(String query, String action) {
        A11yService s = instance;
        if (s == null || query == null || query.isEmpty()) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo hit = findText(root, query.toLowerCase());
        if (hit == null) return false;
        switch (action) {
            case "click":     return gestureFrom(hit, AccessibilityNodeInfo.ACTION_CLICK, false);
            case "longclick": return gestureFrom(hit, AccessibilityNodeInfo.ACTION_LONG_CLICK, true);
            case "focus":     return hit.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            case "copy":      return hit.performAction(AccessibilityNodeInfo.ACTION_COPY);
            case "paste":     return hit.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            case "cut":       return hit.performAction(AccessibilityNodeInfo.ACTION_CUT);
            case "expand":    return hit.performAction(AccessibilityNodeInfo.ACTION_EXPAND);
            case "collapse":  return hit.performAction(AccessibilityNodeInfo.ACTION_COLLAPSE);
            case "dismiss":   return hit.performAction(AccessibilityNodeInfo.ACTION_DISMISS);
            case "select":    return hit.performAction(AccessibilityNodeInfo.ACTION_SELECT);
            default:          return false;
        }
    }

    private static boolean gestureFrom(AccessibilityNodeInfo hit, int action, boolean longPress) {
        AccessibilityNodeInfo n = hit;
        for (int i = 0; i < 8 && n != null; i++) {
            if (longPress ? n.isLongClickable() : n.isClickable()) return n.performAction(action);
            n = n.getParent();
        }
        return hit.performAction(action);
    }

    private static AccessibilityNodeInfo findText(AccessibilityNodeInfo n, String q) {
        if (n == null) return null;
        CharSequence t = n.getText(), d = n.getContentDescription();
        if ((t != null && t.toString().toLowerCase().contains(q))
                || (d != null && d.toString().toLowerCase().contains(q))) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findText(n.getChild(i), q);
            if (r != null) return r;
        }
        return null;
    }

    static boolean scroll(boolean backward) {
        A11yService s = instance;
        if (s == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo sc = findScrollable(root);
        return sc != null && sc.performAction(backward
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
    }

    private static AccessibilityNodeInfo findScrollable(AccessibilityNodeInfo n) {
        if (n == null) return null;
        if (n.isScrollable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findScrollable(n.getChild(i));
            if (r != null) return r;
        }
        return null;
    }

    static JSONArray notes() {
        JSONArray a = new JSONArray();
        synchronized (NOTES) { for (JSONObject o : NOTES) a.put(o); }
        return a;
    }

    static JSONObject foreground() throws Exception {
        return new JSONObject().put("pkg", fgPkg).put("activity", fgCls);
    }

    /** A silent screenshot through the accessibility service — no MediaProjection consent dialog. Returns the
     *  PNG bytes, or null when the service is off or the platform is below API 30, so the caller falls back to
     *  the projection path. The latch resolves on the platform callback; the ceiling only bounds a lost one. */
    static byte[] screenshotPng() {
        A11yService s = instance;
        if (s == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<byte[]> out = new AtomicReference<>();
        try {
            s.takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult r) {
                    HardwareBuffer hb = r.getHardwareBuffer();
                    try {
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                        if (hw != null) {
                            Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                            hw.recycle();
                            if (soft != null) {
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                soft.compress(Bitmap.CompressFormat.PNG, 100, bos);
                                soft.recycle();
                                out.set(bos.toByteArray());
                            }
                        }
                    } finally {
                        hb.close();
                        done.countDown();
                    }
                }
                @Override public void onFailure(int code) { done.countDown(); }
            });
            done.await(5, TimeUnit.SECONDS);
        } catch (Exception ignored) { }
        return out.get();
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int kc = event.getKeyCode();
            if (kc == KeyEvent.KEYCODE_VOLUME_UP) Events.push("vol+");
            else if (kc == KeyEvent.KEYCODE_VOLUME_DOWN) Events.push("vol-");
        }
        return false;
    }

    static boolean nav(String action) {
        A11yService s = instance;
        if (s == null) return false;
        int a;
        switch (action) {
            case "back": a = GLOBAL_ACTION_BACK; break;
            case "home": a = GLOBAL_ACTION_HOME; break;
            case "recents": a = GLOBAL_ACTION_RECENTS; break;
            case "notifications": a = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quicksettings": a = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "power": a = GLOBAL_ACTION_POWER_DIALOG; break;
            case "split": a = GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN; break;
            case "lock": a = Build.VERSION.SDK_INT >= 28 ? GLOBAL_ACTION_LOCK_SCREEN : GLOBAL_ACTION_HOME; break;
            case "dismissshade": a = GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE; break;
            case "allapps": a = GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS; break;
            case "dpadup": a = GLOBAL_ACTION_DPAD_UP; break;
            case "dpaddown": a = GLOBAL_ACTION_DPAD_DOWN; break;
            case "dpadleft": a = GLOBAL_ACTION_DPAD_LEFT; break;
            case "dpadright": a = GLOBAL_ACTION_DPAD_RIGHT; break;
            case "dpadcenter": a = GLOBAL_ACTION_DPAD_CENTER; break;
            default: return false;
        }
        return s.performGlobalAction(a);
    }

    static boolean gesture(int x1, int y1, int x2, int y2, int ms) {
        A11yService s = instance;
        if (s == null) return false;
        Path p = new Path();
        p.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(p, 0, Math.max(1, ms));
        return s.dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    static boolean setText(String text) {
        A11yService s = instance;
        if (s == null) return false;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus == null) return false;
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        focus.recycle();
        return ok;
    }

    static JSONArray tree() {
        A11yService s = instance;
        JSONArray out = new JSONArray();
        if (s == null) return out;
        walk(s.getRootInActiveWindow(), out, 0);
        return out;
    }

    private static void walk(AccessibilityNodeInfo n, JSONArray out, int depth) {
        if (n == null || out.length() >= 300 || depth > 40) return;
        try {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            if ((t != null && t.length() > 0) || (d != null && d.length() > 0)) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                JSONObject o = new JSONObject();
                if (t != null && t.length() > 0) o.put("text", t.toString());
                if (d != null && d.length() > 0) o.put("desc", d.toString());
                o.put("cls", String.valueOf(n.getClassName()));
                o.put("bounds", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom));
                o.put("clickable", n.isClickable());
                out.put(o);
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                walk(c, out, depth + 1);
                if (c != null) c.recycle();
            }
        } catch (Exception ignored) { }
    }
}
