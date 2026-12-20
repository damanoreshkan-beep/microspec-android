package apk.microspec;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;

/** The trigger queue behind the hook router. LanServer's /t/<key> pushes a key here; control.events drains
 *  it, optionally waiting a few seconds so the terminal can long-poll instead of hammering the socket. */
final class Events {
    private static final Object LOCK = new Object();
    private static final ArrayDeque<JSONObject> Q = new ArrayDeque<>();
    private static final int CAP = 64;

    static void push(String key) {
        synchronized (LOCK) {
            try {
                Q.addLast(new JSONObject().put("key", key).put("ts", System.currentTimeMillis()));
            } catch (Exception ignored) { }
            while (Q.size() > CAP) Q.removeFirst();
            LOCK.notifyAll();
        }
    }

    static JSONObject read(JSONObject args) throws Exception {
        int wait = Math.max(0, Math.min(args.optInt("wait", 0), 55));
        long deadline = System.currentTimeMillis() + wait * 1000L;
        synchronized (LOCK) {
            while (Q.isEmpty()) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                LOCK.wait(left);
            }
            JSONArray a = new JSONArray();
            while (!Q.isEmpty()) a.put(Q.removeFirst());
            return new JSONObject().put("events", a);
        }
    }
}
