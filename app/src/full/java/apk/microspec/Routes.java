package apk.microspec;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.XmlResourceParser;

import org.json.JSONArray;
import org.json.JSONObject;

import org.xmlpull.v1.XmlPullParser;

import java.util.LinkedHashSet;
import java.util.Set;

final class Routes {

    static JSONObject read(Context ctx, JSONObject args) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String only = args.optString("pkg", "");
        JSONArray apps = new JSONArray();
        for (ApplicationInfo a : pm.getInstalledApplications(0)) {
            if (!only.isEmpty() && !only.equals(a.packageName)) continue;
            boolean launcher = pm.getLaunchIntentForPackage(a.packageName) != null;
            JSONArray routes = routesOf(ctx, a.packageName);
            if (!launcher && routes.length() == 0) continue;
            apps.put(new JSONObject()
                    .put("pkg", a.packageName)
                    .put("label", String.valueOf(pm.getApplicationLabel(a)))
                    .put("launcher", launcher)
                    .put("routes", routes));
        }
        return new JSONObject().put("count", apps.length()).put("apps", apps);
    }

    private static JSONArray routesOf(Context ctx, String pkg) {
        JSONArray out = new JSONArray();
        XmlResourceParser p = null;
        try {
            Context other = ctx.createPackageContext(pkg, 0);
            p = other.getAssets().openXmlResourceParser("AndroidManifest.xml");
            String component = null;
            boolean exported = false;
            boolean inFilter = false, view = false, deflt = false;
            Set<String> schemes = new LinkedHashSet<>(), hosts = new LinkedHashSet<>(), paths = new LinkedHashSet<>();
            for (int e = p.next(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
                String tag = p.getName();
                if (e == XmlPullParser.START_TAG) {
                    if ("activity".equals(tag) || "activity-alias".equals(tag)) {
                        component = attr(other, p, android.R.attr.name);
                        exported = !"false".equals(attr(other, p, android.R.attr.exported));
                    } else if ("intent-filter".equals(tag) && component != null) {
                        inFilter = true;
                        view = false;
                        deflt = false;
                        schemes.clear();
                        hosts.clear();
                        paths.clear();
                    } else if (inFilter && "action".equals(tag)) {
                        view |= Intent.ACTION_VIEW.equals(attr(other, p, android.R.attr.name));
                    } else if (inFilter && "category".equals(tag)) {
                        deflt |= Intent.CATEGORY_DEFAULT.equals(attr(other, p, android.R.attr.name));
                    } else if (inFilter && "data".equals(tag)) {
                        add(schemes, attr(other, p, android.R.attr.scheme), "", "");
                        add(hosts, attr(other, p, android.R.attr.host), "", "");
                        add(paths, attr(other, p, android.R.attr.path), "", "");
                        add(paths, attr(other, p, android.R.attr.pathPrefix), "", "*");
                        add(paths, attr(other, p, android.R.attr.pathSuffix), "*", "");
                        add(paths, attr(other, p, android.R.attr.pathPattern), "", "");
                        add(paths, attr(other, p, android.R.attr.pathAdvancedPattern), "", "");
                    }
                } else if (e == XmlPullParser.END_TAG) {
                    if ("intent-filter".equals(tag)) {
                        if (inFilter && exported && view && deflt && !schemes.isEmpty()) {
                            out.put(new JSONObject()
                                    .put("activity", component)
                                    .put("schemes", new JSONArray(schemes))
                                    .put("hosts", new JSONArray(hosts))
                                    .put("paths", new JSONArray(paths)));
                        }
                        inFilter = false;
                    } else if ("activity".equals(tag) || "activity-alias".equals(tag)) {
                        component = null;
                    }
                }
            }
        } catch (Exception e) {
            ShellBridge.log("routes " + pkg + " " + e);
        } finally {
            if (p != null) p.close();
        }
        return out;
    }

    private static void add(Set<String> into, String value, String before, String after) {
        if (value != null && !value.isEmpty()) into.add(before + value + after);
    }

    private static String attr(Context other, XmlResourceParser p, int id) {
        for (int i = 0; i < p.getAttributeCount(); i++) {
            if (p.getAttributeNameResource(i) != id) continue;
            String v = p.getAttributeValue(i);
            if (v != null && v.startsWith("@")) {
                try { return other.getString(Integer.parseInt(v.substring(1))); } catch (Exception e) { return null; }
            }
            return v;
        }
        return null;
    }
}
