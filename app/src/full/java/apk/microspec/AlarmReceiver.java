package apk.microspec;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** An alarm came due: post its notification. Runs with the app closed — that is the entire point. */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String id = intent.getStringExtra("id");
        String title = intent.getStringExtra("title");
        if (title == null || title.isEmpty()) return;
        Notifier.post(ctx, id, title, intent.getStringExtra("body"), false);
        Alarms.forget(ctx, id);      // one-shot: stop reporting it as pending
    }
}
