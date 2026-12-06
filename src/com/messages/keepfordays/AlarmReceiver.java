package com.messages.keepfordays;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** v1.1.3 HYBRID SCHEDULE: exact-alarm twin of the persisted
 *  JobScheduler job (RetentionJob). Fired AT the run instant even in
 *  deep doze, where job batching can defer the run by hours. Runs the
 *  same shared pass body (Ops.runScheduledPass) — record fire, re-arm
 *  BOTH twins for tomorrow, provisioned pass, verdict notification.
 *  goAsync keeps the process alive for the ~1s provider pass. */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(final Context context, final Intent intent) {
        if (!Ops.scheduleEnabled(context)) return;
        Log2.line(context, "alarm fired");
        final android.content.BroadcastReceiver.PendingResult pr = goAsync();
        Ops.runScheduledPass(context, new Runnable() {
            @Override
            public void run() {
                pr.finish();
            }
        });
    }
}
