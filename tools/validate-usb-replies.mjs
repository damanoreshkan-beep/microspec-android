import assert from "node:assert/strict";

const source = new URL("../app/src/full/java/apk/microspec/UsbReplies.java", import.meta.url);
const stubs = {
  "android.net.Uri": `class Uri {
    private String value;
    public static Uri parse(String value) { Uri uri = new Uri(); uri.value = value; return uri; }
    public String toString() { return value; }
  }`,
  "android.webkit.ValueCallback": "interface ValueCallback<T> { void onReceiveValue(T value); }",
  "android.webkit.WebMessage": `class WebMessage {
    private final String data;
    private final WebMessagePort[] ports;
    public WebMessage(String data) { this(data, null); }
    public WebMessage(String data, WebMessagePort[] ports) { this.data = data; this.ports = ports; }
    public String getData() { return data; }
    public WebMessagePort[] getPorts() { return ports; }
  }`,
  "android.webkit.WebMessagePort": `class WebMessagePort {
    public abstract static class WebMessageCallback {
      public abstract void onMessage(WebMessagePort port, WebMessage message);
    }
    public WebMessageCallback callback;
    public int sends, closes;
    public String last;
    public boolean broken;
    public void setWebMessageCallback(WebMessageCallback callback) { this.callback = callback; }
    public void receive(String data) { callback.onMessage(this, new WebMessage(data)); }
    public void postMessage(WebMessage message) {
      if (closes > 0) throw new AssertionError("closed port");
      if (broken) throw new IllegalStateException();
      sends++;
      last = message.getData();
    }
    public void close() { closes++; }
  }`,
  "android.webkit.WebView": `class WebView {
    public int evaluations, channels, offers;
    public String script, origin;
    public Runnable timer;
    public ValueCallback<String> evaluated;
    public WebMessagePort local, peer;
    public WebMessage offer;
    public boolean postDelayed(Runnable task, long delay) { timer = task; return true; }
    public boolean removeCallbacks(Runnable task) { if (timer == task) timer = null; return true; }
    public void evaluateJavascript(String script, ValueCallback<String> callback) {
      evaluations++;
      this.script = script;
      evaluated = callback;
    }
    public WebMessagePort[] createWebMessageChannel() {
      channels++;
      local = new WebMessagePort();
      peer = new WebMessagePort();
      return new WebMessagePort[] { local, peer };
    }
    public void postWebMessage(WebMessage message, android.net.Uri target) {
      offers++;
      offer = message;
      origin = target.toString();
    }
  }`,
};

const checks = `package apk.microspec;
import android.webkit.*;

public class UsbRepliesCheck extends WebView {
    static final String ORIGIN = "https://app.example:8443";
    int ready, failed;
    void open(int session) { UsbReplies.open(this, ORIGIN, session, () -> ready++, () -> failed++); }
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    void connect(int session) {
        open(session);
        check(channels == 0 && !UsbReplies.send(session, "early"), "before listener");
        evaluated.onReceiveValue("true");
        check(channels == 1 && offers == 1 && ORIGIN.equals(origin), "exact target origin");
        check(offer.getPorts().length == 1 && offer.getPorts()[0] == peer, "transfer peer only");
        check(!offer.getData().isEmpty() && script.equals(UsbReplies.listener(offer.getData())), "matching ticket");
        local.receive("other");
        check(ready == 0 && !UsbReplies.send(session, "early") && local.sends == 0, "before ready");
    }
    public static void main(String[] args) {
        UsbRepliesCheck stream = new UsbRepliesCheck();
        stream.connect(1);
        Runnable late = stream.timer;
        stream.local.receive("ready");
        stream.local.receive("ready");
        late.run();
        check(stream.ready == 1 && stream.failed == 0 && stream.timer == null, "ready once");
        UsbReplies.close(99);
        check(!UsbReplies.send(2, "wrong"), "session mismatch");
        String block = java.util.Base64.getEncoder().encodeToString(new byte[262144]);
        for (int i = 0; i < 2309; i++) check(UsbReplies.send(1, block), "bulk delivery");
        check(stream.local.sends == 2309 && block.equals(stream.local.last), "payload");
        check(stream.evaluations == 1 && stream.offers == 1 && stream.peer.sends == 0, "one listener");
        UsbReplies.close(1);
        UsbReplies.close();
        check(stream.local.closes == 1 && !UsbReplies.send(1, "late"), "idempotent close");
        UsbRepliesCheck rejected = new UsbRepliesCheck();
        rejected.open(2);
        rejected.evaluated.onReceiveValue("false");
        check(rejected.failed == 1 && rejected.channels == 0 && rejected.timer == null, "listener failure");
        UsbRepliesCheck stale = new UsbRepliesCheck();
        stale.open(3);
        UsbReplies.close();
        UsbRepliesCheck expired = new UsbRepliesCheck();
        expired.connect(4);
        expired.timer.run();
        check(expired.failed == 1 && expired.local.closes == 1, "handshake timeout");
        UsbRepliesCheck fresh = new UsbRepliesCheck();
        fresh.connect(5);
        stale.evaluated.onReceiveValue("true");
        expired.local.receive("ready");
        check(stale.channels == 0 && expired.ready == 0 && !UsbReplies.send(5, "early"), "stale callbacks");
        fresh.local.receive("ready");
        check(fresh.ready == 1 && UsbReplies.send(5, "current"), "new session");
        fresh.local.broken = true;
        check(!UsbReplies.send(5, "broken") && fresh.local.closes == 1, "port failure");
        UsbRepliesCheck detached = new UsbRepliesCheck();
        detached.connect(6);
        UsbReplies.close(6);
        detached.local.receive("ready");
        check(detached.ready == 0 && detached.failed == 1 && detached.local.closes == 1, "detach during setup");
        System.out.print(stream.offer.getData() + "\\n" + stream.script);
    }
}`;

function verifyListener(ticket, script) {
  const handlers = new Set(), replies = [], sent = [];
  let expire;
  const view = {
    addEventListener(type, fn) { assert.equal(type, "message"); handlers.add(fn); },
    removeEventListener(type, fn) { assert.equal(type, "message"); handlers.delete(fn); },
    setTimeout(fn) { expire = fn; },
    dispatchEvent() { assert.fail("USB replies must stay on the dedicated port"); },
  };
  const install = new Function("window", "return " + script);
  const port = { postMessage: (data) => sent.push(data) };
  const offer = (isTrusted, data, ports) => {
    for (const fn of handlers) fn({ isTrusted, data, ports });
  };
  assert.equal(install(view), false);
  view.__msShellReply = {};
  assert.equal(install(view), false);
  assert.equal(handlers.size, 0);
  view.__msShellReply = (reply) => replies.push(reply);
  assert.equal(install(view), true);
  view.__msShellReply = () => assert.fail("listener did not capture the registered receiver");
  offer(false, ticket, [port]);
  offer(true, "wrong", [port]);
  offer(true, ticket, []);
  offer(true, ticket, [port, port]);
  assert.deepEqual(sent, []);
  offer(true, ticket, [port]);
  offer(true, ticket, [port]);
  assert.deepEqual(sent, ["ready"]);
  const reply = { id: "1", ok: true, value: { len: 1, data: "AQ==" } };
  port.onmessage({ data: JSON.stringify(reply) });
  assert.deepEqual(replies, [reply]);
  delete view.__msShellReply;
  port.onmessage({ data: JSON.stringify(reply) });
  assert.deepEqual(replies, [reply, reply]);
  view.__msShellReply = (reply) => replies.push(reply);
  assert.equal(install(view), true);
  expire();
  assert.equal(handlers.size, 0);
}

const tmp = await Deno.makeTempDir({ dir: new URL("../", import.meta.url).pathname, prefix: ".usb-replies-" });
try {
  const files = [source.pathname, tmp + "/UsbRepliesCheck.java"];
  await Deno.writeTextFile(files[1], checks);
  for (const [type, body] of Object.entries(stubs)) {
    const split = type.lastIndexOf(".");
    const path = tmp + "/" + type.slice(split + 1) + ".java";
    await Deno.writeTextFile(path, "package " + type.slice(0, split) + "; public " + body);
    files.push(path);
  }
  const compile = new Deno.Command("javac", {
    args: ["--release", "8", "-Xlint:-options", "-proc:none", "-d", tmp, ...files], stderr: "inherit",
  });
  if (!(await compile.output()).success) throw new Error("javac failed");
  const run = await new Deno.Command("java", {
    args: ["-cp", tmp, "apk.microspec.UsbRepliesCheck"], stderr: "inherit",
  }).output();
  if (!run.success) throw new Error("USB reply channel failed");
  const [ticket, ...script] = new TextDecoder().decode(run.stdout).split("\n");
  verifyListener(ticket, script.join("\n"));
  console.log("USB reply handshake, session, bulk delivery, callbacks and close passed");
} finally {
  await Deno.remove(tmp, { recursive: true });
}
