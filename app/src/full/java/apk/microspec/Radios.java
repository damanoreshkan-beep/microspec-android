package apk.microspec;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * Wi-Fi and cellular — two things no browser exposes in any form, on any platform.
 *
 * Both need ACCESS_FINE_LOCATION even though neither is "location": Android treats what you can SEE
 * around you as location data, which is correct. Both also need location services switched on device-wide,
 * and return empty rather than failing when it is off — so an empty list is reported as empty, never
 * dressed up as an error.
 */
final class Radios {

    private static boolean noLocation(Context ctx) {
        return ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED;
    }

    // ---- wifi --------------------------------------------------------------

    static JSONObject scan(Context ctx) throws Exception {
        if (noLocation(ctx)) throw new Exception("denied");
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) throw new Exception("unavailable");

        // startScan is throttled to 4 calls per 2 minutes in the foreground (Android 9+) and returns false
        // when it refuses. getScanResults still answers — with the PREVIOUS results — so the caller is told
        // which of the two it got instead of reading a repeat as "nothing moved".
        boolean fresh;
        try { fresh = wm.startScan(); } catch (Exception e) { fresh = false; }

        JSONArray out = new JSONArray();
        List<ScanResult> results = wm.getScanResults();
        if (results != null) for (ScanResult r : results) {
            JSONObject o = new JSONObject();
            String ssid = Build.VERSION.SDK_INT >= 33 ? r.getWifiSsid() == null ? "" : r.getWifiSsid().toString() : r.SSID;
            o.put("ssid", ssid == null ? "" : ssid.replace("\"", ""));
            o.put("bssid", r.BSSID == null ? "" : r.BSSID);
            o.put("rssi", r.level);
            o.put("freq", r.frequency);
            o.put("caps", r.capabilities == null ? "" : r.capabilities);
            o.put("at", r.timestamp);
            o.put("width", r.channelWidth);
            // is80211mcResponder is the only flag on this whole object that leads to a REAL distance:
            // Wi-Fi RTT ranges to an FTM responder at 1-2 m, where RSSI cannot honestly claim metres at
            // all. Most home routers answer false, so it is reported and never assumed.
            if (Build.VERSION.SDK_INT >= 23) o.put("ftm", r.is80211mcResponder());
            if (Build.VERSION.SDK_INT >= 30) o.put("std", r.getWifiStandard());
            out.put(o);
        }
        return new JSONObject().put("networks", out).put("throttled", !fresh);
    }

    static JSONObject info(Context ctx) throws Exception {
        if (noLocation(ctx)) throw new Exception("denied");
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) throw new Exception("unavailable");
        WifiInfo w = wm.getConnectionInfo();
        if (w == null || w.getNetworkId() == -1) return new JSONObject().put("connected", false);
        String ssid = w.getSSID() == null ? "" : w.getSSID().replace("\"", "");
        int ip = w.getIpAddress();
        return new JSONObject()
                .put("connected", true)
                .put("ssid", ssid)
                .put("bssid", w.getBSSID() == null ? "" : w.getBSSID())
                .put("rssi", w.getRssi())
                .put("freq", Build.VERSION.SDK_INT >= 21 ? w.getFrequency() : 0)
                .put("ip", ip == 0 ? "" : String.format("%d.%d.%d.%d", ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff));
    }

    // ---- cellular ----------------------------------------------------------

    static JSONObject cells(Context ctx) throws Exception {
        if (noLocation(ctx)) throw new Exception("denied");
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) throw new Exception("denied");
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) throw new Exception("unavailable");

        JSONArray out = new JSONArray();
        List<CellInfo> all;
        try { all = tm.getAllCellInfo(); } catch (SecurityException e) { throw new Exception("denied"); }
        if (all != null) for (CellInfo c : all) {
            JSONObject o = new JSONObject().put("serving", c.isRegistered());
            if (c instanceof CellInfoLte) {
                CellInfoLte x = (CellInfoLte) c;
                CellIdentityLte id = x.getCellIdentity();
                o.put("type", "lte").put("rssi", x.getCellSignalStrength().getDbm())
                 .put("cid", id.getCi()).put("lac", id.getTac()).put("pci", id.getPci()).put("arfcn", id.getEarfcn());
                if (Build.VERSION.SDK_INT >= 28) { putMccMnc(o, id.getMccString(), id.getMncString()); }
            } else if (c instanceof CellInfoGsm) {
                CellInfoGsm x = (CellInfoGsm) c;
                CellIdentityGsm id = x.getCellIdentity();
                o.put("type", "gsm").put("rssi", x.getCellSignalStrength().getDbm())
                 .put("cid", id.getCid()).put("lac", id.getLac());
                if (Build.VERSION.SDK_INT >= 28) { putMccMnc(o, id.getMccString(), id.getMncString()); o.put("arfcn", id.getArfcn()); }
            } else if (c instanceof CellInfoWcdma) {
                CellInfoWcdma x = (CellInfoWcdma) c;
                CellIdentityWcdma id = x.getCellIdentity();
                o.put("type", "wcdma").put("rssi", x.getCellSignalStrength().getDbm())
                 .put("cid", id.getCid()).put("lac", id.getLac());
                if (Build.VERSION.SDK_INT >= 28) { putMccMnc(o, id.getMccString(), id.getMncString()); o.put("arfcn", id.getUarfcn()); }
            } else if (Build.VERSION.SDK_INT >= 29 && c instanceof CellInfoNr) {
                CellInfoNr x = (CellInfoNr) c;
                CellIdentityNr id = (CellIdentityNr) x.getCellIdentity();
                o.put("type", "nr").put("rssi", x.getCellSignalStrength().getDbm())
                 .put("pci", id.getPci()).put("arfcn", id.getNrarfcn());
                putMccMnc(o, id.getMccString(), id.getMncString());
            } else {
                continue;   // a radio type this build does not model is skipped, not guessed at
            }
            out.put(o);
        }
        return new JSONObject().put("cells", out);
    }

    private static void putMccMnc(JSONObject o, String mcc, String mnc) throws Exception {
        try { if (mcc != null) o.put("mcc", Integer.parseInt(mcc)); } catch (NumberFormatException ignored) { }
        try { if (mnc != null) o.put("mnc", Integer.parseInt(mnc)); } catch (NumberFormatException ignored) { }
    }
}
