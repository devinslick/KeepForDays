package com.messages.keepfordays;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** One-shot chained daily job (v1.5.5 chaining retained; v1.8.0 body):
 *  armed by Ops.armNextRun for the configured run hour; at every fire it
 *  RE-ARMS tomorrow's job FIRST (a failed run never orphans the chain),
 *  then runs the provider pass DIRECTLY — provisioned mode needs no
 *  screen, no a11y, no WADB, no Wi-Fi, so a locked/asleep 03:00 run just
 *  runs. (The legacy FSI/unlock-defer machinery is gone;
 *  UnlockReceiver is deleted.) NOTE: force-stop suspends jobs
 *  platform-wide until the app is next launched — the panel shows an
 *  OVERDUE flag.
 *
 *  v1.1.3 HYBRID: this job is one of TWO triggers for the same pass —
 *  the exact-alarm twin (AlarmReceiver) fires AT the run instant even in
 *  deep doze (a doze-deferred job ran 7h late on 2026-12-06). Whichever
 *  twin fires first re-arms both, so the other never double-runs. The
 *  shared pass body lives in Ops.runScheduledPass. */
public class RetentionJob extends JobService {

    @Override
    public boolean onStartJob(final JobParameters params) {
        if (!Ops.scheduleEnabled(this)) {
            jobFinished(params, false);
            return false;
        }
        Log2.line(this, "job fired");
        Ops.runScheduledPass(this, new Runnable() {
            @Override
            public void run() {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
