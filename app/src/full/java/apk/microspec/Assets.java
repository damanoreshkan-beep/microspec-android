package apk.microspec;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.Locale;

final class Assets {
    private Assets() {}

    static File dir(Context ctx) {
        File d = new File(ctx.getApplicationContext().getFilesDir(), "assets");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static String key(String ref) throws Exception {
        String h = (ref.startsWith("sha256:") ? ref.substring(7) : ref).toLowerCase(Locale.ROOT);
        if (!h.matches("[0-9a-f]{64}")) throw new Exception("badRef");
        return h;
    }

    static String sha256(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static byte[] read(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new FileInputStream(f))) { in.readFully(b); }
        return b;
    }

    static byte[] bytes(Context ctx, JSONObject args, String missing) throws Exception {
        String ref = args.optString("ref", "");
        if (!ref.isEmpty()) {
            File f = new File(dir(ctx), key(ref));
            if (!f.isFile()) throw new Exception("noAsset");
            return read(f);
        }
        String data = args.optString("data", "");
        if (data.isEmpty()) throw new Exception(missing);
        return Base64.decode(data, Base64.DEFAULT);
    }

    static JSONObject put(Context ctx, JSONObject args) throws Exception {
        String h = key(args.optString("hash", ""));
        String data = args.optString("data", "");
        if (data.isEmpty()) throw new Exception("noData");
        byte[] b = Base64.decode(data, Base64.DEFAULT);
        if (!sha256(b).equals(h)) throw new Exception("hashMismatch");
        File dst = new File(dir(ctx), h);
        if (!dst.isFile()) {
            File tmp = new File(dir(ctx), h + ".part");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(dst)) throw new Exception("storeFailed");
        }
        return new JSONObject().put("hash", h).put("bytes", b.length);
    }

    static JSONObject get(Context ctx, JSONObject args) throws Exception {
        String h = key(args.optString("ref", ""));
        File f = new File(dir(ctx), h);
        if (!f.isFile()) throw new Exception("noAsset");
        byte[] b = read(f);
        return new JSONObject().put("hash", h).put("bytes", b.length).put("base64", Base64.encodeToString(b, Base64.NO_WRAP));
    }

    static JSONObject resolve(Context ctx, String action, JSONObject args) throws Exception {
        if (args == null || !args.has("ref") || action.startsWith("assets.")) return args;
        if (args.has("data") || args.has("base64")) return args;
        String b64 = Base64.encodeToString(read(existing(ctx, args.getString("ref"))), Base64.NO_WRAP);
        JSONObject out = new JSONObject(args.toString());
        out.remove("ref");
        return out.put("data", b64).put("base64", b64);
    }

    private static File existing(Context ctx, String ref) throws Exception {
        File f = new File(dir(ctx), key(ref));
        if (!f.isFile()) throw new Exception("noAsset");
        return f;
    }

    static JSONObject has(Context ctx, JSONObject args) throws Exception {
        JSONArray in = args.optJSONArray("hashes");
        JSONArray have = new JSONArray(), missing = new JSONArray();
        if (in != null) {
            for (int i = 0; i < in.length(); i++) {
                String h = key(in.optString(i, ""));
                (new File(dir(ctx), h).isFile() ? have : missing).put(h);
            }
        }
        return new JSONObject().put("have", have).put("missing", missing);
    }
}
