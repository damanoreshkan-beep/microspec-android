package apk.microspec;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * A file browser without the permission that makes an app unexplainable.
 *
 * MANAGE_EXTERNAL_STORAGE would give the whole filesystem in one go — and it is exactly the kind of
 * declaration that reads as spyware and that Play Protect scrutinises. The Storage Access Framework asks
 * the USER for a folder instead: they pick it once, we take a persistable grant, and from then on that
 * subtree is ours to list, read and write. The scope is the user's choice rather than our claim.
 *
 * DocumentsContract is framework API — AndroidX's DocumentFile wraps it and would cost a dependency the
 * shell does not have.
 */
final class Files {

    /** The name to show for a granted tree. MainActivity owns the picking; this owns the content. */
    static String label(Uri tree) { return nameOfTree(tree); }

    /** Every folder the user has already granted — the page can offer them without asking again. */
    static JSONObject roots(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (android.content.UriPermission p : ctx.getContentResolver().getPersistedUriPermissions()) {
            if (!p.isReadPermission()) continue;
            JSONObject o = new JSONObject().put("uri", p.getUri().toString());
            o.put("name", nameOfTree(p.getUri()));
            out.put(o);
        }
        return new JSONObject().put("roots", out);
    }

    private static String nameOfTree(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        if (id == null) return tree.getLastPathSegment();
        int colon = id.lastIndexOf(':');
        String tail = colon >= 0 ? id.substring(colon + 1) : id;
        return tail.isEmpty() ? id : tail;
    }

    /**
     * Children of a folder. `uri` is either a tree (a granted root) or a document id inside one — the
     * page never builds these strings itself, it passes back what a previous list returned.
     */
    static JSONObject list(Context ctx, JSONObject args) throws Exception {
        Uri tree = Uri.parse(args.getString("uri"));
        String docId = args.has("docId") && !args.isNull("docId")
                ? args.getString("docId")
                : DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);

        JSONArray out = new JSONArray();
        Cursor c = ctx.getContentResolver().query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        }, null, null, null);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    String mime = c.getString(2);
                    out.put(new JSONObject()
                            .put("docId", c.getString(0))
                            .put("name", c.getString(1))
                            .put("mime", mime == null ? "" : mime)
                            .put("dir", DocumentsContract.Document.MIME_TYPE_DIR.equals(mime))
                            .put("size", c.getLong(3))
                            .put("at", c.getLong(4)));
                }
            } finally { c.close(); }
        }
        return new JSONObject().put("uri", tree.toString()).put("docId", docId).put("entries", out);
    }

    /** Read one document. Capped, because the bytes cross the bridge as base64 in a single frame. */
    static JSONObject read(Context ctx, JSONObject args) throws Exception {
        Uri tree = Uri.parse(args.getString("uri"));
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, args.getString("docId"));
        InputStream in = ctx.getContentResolver().openInputStream(doc);
        if (in == null) throw new Exception("unavailable");
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try {
            byte[] chunk = new byte[8192];
            int n, total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > 8 * 1024 * 1024) throw new Exception("too large");
                buf.write(chunk, 0, n);
            }
        } finally { in.close(); }
        return new JSONObject()
                .put("docId", args.getString("docId"))
                .put("bytes", buf.size())
                .put("base64", Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP));
    }

    /**
     * The share sheet — the one way out of the app, and WebView has no navigator.share to reach it.
     *
     * Bytes go through MediaStore rather than a FileProvider: a provider means a manifest entry, an xml
     * paths file and a second way to get URI grants wrong, while MediaStore needs no permission at all on
     * API 29+ and leaves the file somewhere the user can find again after the sheet closes.
     */
    static JSONObject share(Context ctx, JSONObject args) throws Exception {
        String text = args.optString("text", "");
        String b64 = args.optString("base64", "");
        android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
        JSONObject out = new JSONObject().put("shared", true);

        if (!b64.isEmpty()) {
            if (android.os.Build.VERSION.SDK_INT < 29) throw new Exception("unavailable");
            byte[] body = Base64.decode(b64, Base64.DEFAULT);
            String mime = args.optString("mime", "application/octet-stream");
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, args.optString("name", "microspec"));
            v.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
            v.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/microspec");
            Uri uri = ctx.getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("failed");
            OutputStream os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) throw new Exception("unavailable");
            try { os.write(body); } finally { os.close(); }
            send.setType(mime);
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (!text.isEmpty()) send.putExtra(android.content.Intent.EXTRA_TEXT, text);
            out.put("uri", uri.toString()).put("bytes", body.length);
        } else {
            if (text.isEmpty()) throw new Exception("failed");
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_TEXT, text);
        }

        android.content.Intent chooser = android.content.Intent.createChooser(send, null);
        chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(chooser);
        return out;
    }

    /** Create a file in a granted folder and fill it. */
    static JSONObject write(Context ctx, JSONObject args) throws Exception {
        Uri tree = Uri.parse(args.getString("uri"));
        String parent = args.has("docId") && !args.isNull("docId")
                ? args.getString("docId")
                : DocumentsContract.getTreeDocumentId(tree);
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, parent);
        Uri created = DocumentsContract.createDocument(ctx.getContentResolver(), parentUri,
                args.optString("mime", "application/octet-stream"), args.getString("name"));
        if (created == null) throw new Exception("failed");
        byte[] body = Base64.decode(args.getString("base64"), Base64.DEFAULT);
        OutputStream out = ctx.getContentResolver().openOutputStream(created);
        if (out == null) throw new Exception("unavailable");
        try { out.write(body); } finally { out.close(); }
        return new JSONObject().put("docId", DocumentsContract.getDocumentId(created)).put("bytes", body.length);
    }
}
