package apk.microspec;

import android.net.Uri;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;

import java.util.UUID;

final class UsbReplies {
    private static UsbReplies current;
    private final int session;
    private final WebView view;
    private final Runnable timeout;
    private WebMessagePort port;
    private boolean ready;

    private UsbReplies(WebView view, int session, Runnable failed) {
        this.view = view;
        this.session = session;
        timeout = () -> {
            if (current != this || ready) return;
            close();
            failed.run();
        };
    }

    static void open(WebView view, String origin, int session, Runnable ready, Runnable failed) {
        if (current != null && !current.ready) current.timeout.run();
        close();
        if (session <= 0 || !origin.startsWith("https://")) { failed.run(); return; }
        UsbReplies next = new UsbReplies(view, session, failed);
        current = next;
        String ticket = UUID.randomUUID().toString();
        view.postDelayed(next.timeout, 3000);
        try {
            view.evaluateJavascript(listener(ticket), result -> {
                if (current != next) return;
                if (!"true".equals(result)) { next.timeout.run(); return; }
                next.connect(origin, ticket, ready);
            });
        } catch (RuntimeException e) { next.timeout.run(); }
    }

    private void connect(String origin, String ticket, Runnable connected) {
        try {
            WebMessagePort[] pair = view.createWebMessageChannel();
            port = pair[0];
            port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort sender, WebMessage message) {
                    if (current != UsbReplies.this || ready || !"ready".equals(message.getData())) return;
                    ready = true;
                    view.removeCallbacks(timeout);
                    connected.run();
                }
            });
            view.postWebMessage(new WebMessage(ticket, new WebMessagePort[] { pair[1] }), Uri.parse(origin));
        } catch (RuntimeException e) { timeout.run(); }
    }

    static String listener(String ticket) {
        return "(function(){const reply=window.__msShellReply;if(typeof reply!=='function')return false;"
             + "function off(){window.removeEventListener('message',receive)}"
             + "function receive(e){if(!e.isTrusted||e.data!=='" + ticket + "'||e.ports.length!==1)return;"
             + "off();const p=e.ports[0];p.onmessage=function(event){reply(JSON.parse(event.data))};"
             + "p.postMessage('ready')}"
             + "window.addEventListener('message',receive);window.setTimeout(off,3500);return true})()";
    }

    static boolean send(int session, String payload) {
        UsbReplies link = current;
        if (link == null || !link.ready || link.session != session) return false;
        try { link.port.postMessage(new WebMessage(payload)); return true; }
        catch (RuntimeException e) { close(); return false; }
    }

    static void close(int session) {
        UsbReplies link = current;
        if (link == null || link.session != session) return;
        if (link.ready) close();
        else link.timeout.run();
    }

    static void close() {
        UsbReplies old = current;
        current = null;
        if (old == null) return;
        old.view.removeCallbacks(old.timeout);
        if (old.port != null) {
            try { old.port.close(); } catch (RuntimeException ignored) { }
        }
    }
}
