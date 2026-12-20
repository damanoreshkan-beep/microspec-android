package apk.microspec;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class Audit {

    private static final String PREFIX = "android.permission.";

    static JSONObject read(Context ctx) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);

        Set<String> declares = new HashSet<>();
        for (AccessibilityServiceInfo i : am.getInstalledAccessibilityServiceList()) {
            declares.add(i.getResolveInfo().serviceInfo.packageName);
        }

        Set<String> accessibility = components(secure(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        for (AccessibilityServiceInfo i : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            accessibility.add(shortId(i.getId()));
        }

        JSONObject o = new JSONObject()
                .put("at", System.currentTimeMillis())
                .put("accessibility", new JSONArray(accessibility))
                .put("admins", admins(ctx))
                .put("keyboards", keyboards(ctx))
                .put("vpn", vpn(ctx));

        String listeners = secure(ctx, "enabled_notification_listeners");
        if (listeners != null) o.put("listeners", new JSONArray(components(listeners)));
        String keyboard = secure(ctx, Settings.Secure.DEFAULT_INPUT_METHOD);
        if (keyboard != null) o.put("keyboard", shortId(keyboard));

        JSONArray apps = new JSONArray();
        for (PackageInfo p : pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
            apps.put(app(pm, p, declares));
        }
        return o.put("apps", apps);
    }

    private static JSONObject app(PackageManager pm, PackageInfo p, Set<String> declares) throws Exception {
        int systemFlags = android.content.pm.ApplicationInfo.FLAG_SYSTEM | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
        boolean system = p.applicationInfo != null && (p.applicationInfo.flags & systemFlags) != 0;
        JSONObject a = new JSONObject()
                .put("pkg", p.packageName)
                .put("system", system)
                .put("installed", p.firstInstallTime)
                .put("updated", p.lastUpdateTime)
                .put("a11y", declares.contains(p.packageName));
        String from = installer(pm, p.packageName);
        if (from != null) a.put("installer", from);
        if (!system) a.put("granted", granted(p));
        return a;
    }

    private static JSONArray granted(PackageInfo p) {
        JSONArray out = new JSONArray();
        if (p.requestedPermissions == null || p.requestedPermissionsFlags == null) return out;
        for (int i = 0; i < p.requestedPermissions.length; i++) {
            if ((p.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) == 0) continue;
            String name = p.requestedPermissions[i];
            out.put(name.startsWith(PREFIX) ? name.substring(PREFIX.length()) : name);
        }
        return out;
    }

    private static String installer(PackageManager pm, String pkg) {
        try {
            if (Build.VERSION.SDK_INT >= 30) return pm.getInstallSourceInfo(pkg).getInstallingPackageName();
            return pm.getInstallerPackageName(pkg);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray admins(Context ctx) {
        JSONArray out = new JSONArray();
        DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        List<ComponentName> active = dpm == null ? null : dpm.getActiveAdmins();
        if (active != null) for (ComponentName c : active) out.put(c.flattenToShortString());
        return out;
    }

    private static JSONArray keyboards(Context ctx) {
        JSONArray out = new JSONArray();
        InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) for (InputMethodInfo i : imm.getEnabledInputMethodList()) out.put(shortId(i.getId()));
        return out;
    }

    private static boolean vpn(Context ctx) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private static String secure(Context ctx, String key) {
        try {
            return Settings.Secure.getString(ctx.getContentResolver(), key);
        } catch (Exception e) {
            return null;
        }
    }

    private static Set<String> components(String joined) {
        Set<String> out = new LinkedHashSet<>();
        if (joined == null || joined.isEmpty()) return out;
        for (String id : joined.split(":")) if (!id.isEmpty()) out.add(shortId(id));
        return out;
    }

    private static String shortId(String id) {
        ComponentName c = ComponentName.unflattenFromString(id);
        return c == null ? id : c.flattenToShortString();
    }
}
