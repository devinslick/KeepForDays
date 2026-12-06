package com.messages.keepfordays;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** v1.1.3: re-arms the hybrid schedule after a reboot. AlarmManager
 *  alarms are in-memory and die with the device (and are LOST if the
 *  device is off at the run instant); the persisted job resurfaces on
 *  its own. armNextRun normalizes BOTH twins to the next run time, so
 *  the schedule self-heals at boot in every case. BOOT_COMPLETED is a
 *  protected broadcast — only the system can send it. */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        if (!Ops.scheduleEnabled(context)) return;
        Ops.armNextRun(context);
    }
}
