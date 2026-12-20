package apk.microspec;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The loopback server's Model Context Protocol face: a tiny JSON-RPC 2.0 handler so a model runner on the
 * device (a terminal such as Termux) can list and call the control-capability actions as tools. No streaming, no
 * sessions — one request, one JSON reply, because the only client is a process on the same phone reaching
 * 127.0.0.1. Each tool is one action dispatched through ShellBridge.local, which runs synchronously and
 * never touches the WebView, so this is safe off the UI thread.
 */
final class Mcp {

    private static final String PROTOCOL = "2025-06-18";

    static String actionOf(String tool) {
        for (String[] t : McpTools.TOOLS) if (t[0].equals(tool)) return t[1];
        return null;
    }

    /** Handle one JSON-RPC request. Returns the reply JSON, or null for a notification (the caller sends 202). */
    static String handle(Context ctx, String body) {
        JSONObject req;
        try { req = new JSONObject(body); } catch (Exception e) { return error(null, -32700, "parse error"); }
        String method = req.optString("method", "");
        Object id = req.opt("id");
        if (id == null) return null;                       // a notification: initialized, cancelled — nothing to answer

        try {
            if ("initialize".equals(method)) {
                JSONObject r = new JSONObject()
                        .put("protocolVersion", PROTOCOL)
                        .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                        .put("serverInfo", new JSONObject().put("name", "microspec-os").put("version", String.valueOf(Catalogue.BRIDGE_VERSION)));
                return result(id, r);
            }
            if ("tools/list".equals(method)) {
                JSONArray tools = new JSONArray();
                for (String[] t : McpTools.TOOLS) {
                    tools.put(new JSONObject().put("name", t[0]).put("description", t[2]).put("inputSchema", new JSONObject(t[3])));
                }
                return result(id, new JSONObject().put("tools", tools));
            }
            if ("tools/call".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                String name = params == null ? "" : params.optString("name", "");
                String action = actionOf(name);
                if (action == null) return callError(id, "unknown tool: " + name);
                JSONObject args = params.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                try {
                    JSONObject value = ShellBridge.local(ctx, action, args);
                    JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", value.toString()));
                    return result(id, new JSONObject().put("content", content));
                } catch (Exception e) {
                    return callError(id, String.valueOf(e.getMessage()));
                }
            }
            return error(id, -32601, "method not found: " + method);
        } catch (Exception e) {
            return error(id, -32603, String.valueOf(e.getMessage()));
        }
    }

    private static String result(Object id, JSONObject r) throws Exception {
        return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r).toString();
    }

    private static String callError(Object id, String message) throws Exception {
        // A tool that failed is reported INSIDE the result with isError, not as a protocol error, so the
        // model sees the message and can react rather than the whole call being rejected.
        JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", message));
        return result(id, new JSONObject().put("content", content).put("isError", true));
    }

    private static String error(Object id, int code, String message) {
        try {
            JSONObject e = new JSONObject().put("code", code).put("message", message);
            return new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id).put("error", e).toString();
        } catch (Exception ex) { return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"encode\"}}"; }
    }
}
