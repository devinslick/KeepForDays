package com.messages.keepfordays;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Telephony;

/** Core engine: retention window/HA key/schedule persistence, provider
 *  counts (plain READ_SMS), and the delete pass.
 *
 *  v1.8.0 PROVISIONED MODE (eliminates the SMS-role flip; Devin 2026-11-06):
 *  the provider write gate is the WRITE_SMS AppOps op — the role was
 *  only ever the standard vehicle for setting it. One-time shell
 *  provisioning
 *      adb shell appops set com.messages.keepfordays WRITE_SMS allow
 *  (+ the READ_SMS runtime grant) lets this app insert/delete WITHOUT
 *  the role, WITHOUT a11y, WITHOUT WADB — live-verified on GOS/A17
 *  (probe A/B 2026-11-06: role-less deletes ret=100 100->0 and
 *  inserts 3/3 land; role stayed with Google Messages throughout).
 *  The entire role-flip machinery (a11y + WADB) is GONE from this app.
 *
 *  v1.12.0 CALL HISTORY (Devin 2026-11-09): the same retention
 *  policy/actions now cover the call log too (CallLog.Calls, voicemail
 *  rows included). Provisioning is PER-TYPE (Devin decision 1.a): the
 *  SMS/MMS sweep needs the WRITE_SMS appop + READ_SMS, the call sweep
 *  needs its own pair — WRITE_CALL_LOG appop
 *      adb shell appops set com.messages.keepfordays WRITE_CALL_LOG allow
 *  + the READ_CALL_LOG runtime grant. A missing pair SKIPS that data
 *  type loudly and never blocks the other one. Not granting call-log
 *  access is the supported "app never touches calls" posture.
 *
 *  Provider DELETE for an unprivileged caller is a SILENT no-op
 *  (returns 0, no exception) — re-query counts before/after are the
 *  only truth, and the provisioned gate refuses loudly before trying. */
public final class Ops {
    public static final String PREFS = "ca";
    public static final String PKG_SELF = "com.messages.keepfordays";
    public static final int JOB_ID = 42;
    public static final int ALARM_RC = 4242;
    /** v1.1.3: REPORT replies exist to feed the HA companion sensor (the
     *  sensor reads notifications at POST time, so pickup always precedes
     *  expiry); the system removes them this long after posting so the
     *  HA-driven line never lingers in the shade. Verdict/fail/test
     *  notifications are NOT auto-cleared. */
    public static final long HA_REPLY_CLEAR_MS = 30000L;
    static final long DAY_MS = 86400000L;

    private Ops() {
    }

    static SharedPreferences p(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- window / HA key / schedule ----

    /** v1.10.0: the 450-day floor was a testing-era artifact and is
     *  RETIRED (Devin, 2026-11-06). Default window 30 days; any integer
     *  1..36500 accepted — the guard only blocks nonsense values (0 or
     *  a negative window would delete everything immediately). */
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 36500;
    public static final int DEFAULT_DAYS = 30;

    public static int retentionDays(Context c) {
        int d;
        try {
            d = Integer.parseInt(p(c).getString("days", String.valueOf(DEFAULT_DAYS)));
        } catch (Exception e) {
            d = DEFAULT_DAYS;
        }
        if (d < MIN_DAYS) {
            Log2.line(c, "retention window " + d + "d below the minimum —"
                    + " CLAMPED to " + MIN_DAYS + "d (default is "
                    + DEFAULT_DAYS + "d)");
            d = MIN_DAYS;
            setRetentionDays(c, d);
        }
        if (d > MAX_DAYS) d = MAX_DAYS;
        return d;
    }

    /** @return true if saved; REFUSES (loudly) outside [MIN_DAYS, MAX_DAYS]. */
    public static boolean setRetentionDays(Context c, int d) {
        if (d < MIN_DAYS || d > MAX_DAYS) {
            Log2.line(c, "retention window REFUSED: " + d + "d outside ["
                    + MIN_DAYS + "," + MAX_DAYS + "] (any integer in range;"
                    + " default " + DEFAULT_DAYS + "d)");
            return false;
        }
        p(c).edit().putString("days", String.valueOf(d)).commit();
        Log2.line(c, "retention window set to " + d + "d");
        return true;
    }

    public static String haKey(Context c) {
        return p(c).getString("ha_key", "");
    }

    public static void setHaKey(Context c, String k) {
        p(c).edit().putString("ha_key", k == null ? "" : k).commit();
        Log2.line(c, "HA key " + (k == null || k.length() == 0 ? "cleared" : "set"));
    }

    // ---- v1.2.0 deletion scope (address filter) ----
    // When set, retention passes delete only rows whose stored number
    // CONTAINS this substring. v1.2.1: BOTH sides are stripped to bare
    // digits before comparing (nested REPLACE in the WHERE strips
    // - ( ) space + . ) — so a full 10-digit fragment matches formatted
    // stored forms ((512) 555-0199, 1-512-555-0199, +15125550199) and
    // the filter itself may be entered formatted. Rows that do not
    // match are never deleted while a scope is set — the rolling window
    // only applies inside the scope. Validation mirrors SET_KEY (no
    // comma/colon/whitespace — the HA transport's delimiters; kfd_state
    // is a space-separated token line) PLUS the v1.2.1 guard: the
    // stripped fragment must contain at least one digit ("" would match
    // everything — the catastrophic direction).

    public static final int MAX_FILTER_LEN = 32;

    /** @return null when val is a valid scope value (or empty = clear);
     *  otherwise the refusal text. Does NOT persist. v1.2.1: whitespace
     *  is ALLOWED in input (it strips away); comma/colon stay banned
     *  (HA transport + typed-extras delimiters); the value must strip
     *  to at least one digit ("" would match everything — the
     *  catastrophic direction). Callers store digitsOnly(val). */
    public static String checkFilterFormat(String f) {
        if (f == null) f = "";
        f = f.trim();
        if (f.length() == 0) return null;
        if (f.length() > MAX_FILTER_LEN || f.indexOf(',') >= 0
                || f.indexOf(':') >= 0)
            return "1-" + MAX_FILTER_LEN + " chars, no comma/colon";
        if (f.replaceAll("\\D", "").length() == 0)
            return "must contain at least one digit";
        return null;
    }

    /** The canonical stored form: bare digits. */
    public static String digitsOnly(String f) {
        return f == null ? "" : f.replaceAll("\\D", "");
    }

    public static String addrFilter(Context c) {
        String f = p(c).getString("addr_filter", "");
        return f == null ? "" : f;
    }

    /** Validates + persists (normalized to bare digits — kfd_state's
     *  token line stays safe by construction). Empty clears.
     *  @return null when saved; an error message on refusal. */
    public static String setAddrFilter(Context c, String f) {
        if (f == null) f = "";
        f = f.trim();
        String bad = checkFilterFormat(f);
        if (bad != null) {
            Log2.line(c, "deletion scope REFUSED — " + bad);
            return bad;
        }
        f = digitsOnly(f);
        if (f.length() == 0) {
            p(c).edit().putString("addr_filter", "").commit();
            Log2.line(c, "deletion scope CLEARED — all numbers in scope");
            return null;
        }
        p(c).edit().putString("addr_filter", f).commit();
        Log2.line(c, "deletion scope set: only numbers containing '" + f
                + "' are deleted; everything else is KEPT");
        return null;
    }

    /** v1.2.1 SQL fragment: the column stripped to bare digits — nested
     *  REPLACE for the common formatting chars (dashes, parens, spaces,
     *  +, dots). E.164 "+" and formatting both collapse, so a 10-digit
     *  filter matches +15125550199 / (512) 555-0199 / 1-512-555-0199
     *  alike. Applied identically to the filter value in likePattern —
     *  both sides normalize, comparison is pure digit-run substring. */
    static String digitsExpr(String col) {
        String s = col;
        for (char ch : new char[]{'-', '(', ')', ' ', '+', '.'})
            s = "REPLACE(" + s + ",'" + ch + "','')";
        return s;
    }

    /** SQL LIKE pattern for the scope: the filter stripped to bare
     *  digits, wrapped in %. v1.2.1 — digits only, so no LIKE
     *  wildcards can survive; the old ESCAPE '\' machinery is gone. */
    static String likePattern(String f) {
        return "%" + f.replaceAll("\\D", "") + "%";
    }

    // ---- v1.2.0 HA scope arm/commit (same doctrine as SET_WINDOW) ----
    // Setting a scope from none = pure narrowing, applies immediately.
    // Clearing, or switching scopes, WIDENS what the next pass may
    // delete (it un-protects rows the previous scope sheltered) — those
    // only ARM; COMMIT_FILTER applies within the 10-minute expiry.

    public static void armFilterPending(Context c, String val) {
        long exp = System.currentTimeMillis() + PENDING_WINDOW_TTL_MS;
        p(c).edit().putString("ha_pending_filter", val)
              .putLong("ha_pending_filter_exp", exp).commit();
        Log2.line(c, "ha: SET_FILTER ARMED old="
                + (addrFilter(c).length() == 0 ? "(none)" : "'" + addrFilter(c) + "'")
                + " new=" + (val.length() == 0 ? "(none)" : "'" + val + "'")
                + " — send COMMIT_FILTER within 10m");
    }

    /** @return the armed value ("" = armed clear), or null when nothing armed. */
    public static String pendingFilterVal(Context c) {
        return p(c).getString("ha_pending_filter", null);
    }

    public static long pendingFilterExp(Context c) {
        return p(c).getLong("ha_pending_filter_exp", 0L);
    }

    public static void clearFilterPending(Context c) {
        p(c).edit().remove("ha_pending_filter")
              .remove("ha_pending_filter_exp").commit();
    }

    // ---- v1.8.0 provisioning (the appop self-check) ----

    /** OP_WRITE_SMS is hidden from the public SDK (no OPSTR constant);
     *  the string form with the public checkOpNoThrow(String,...) is the
     *  supported self-check on API 29+. checkOp (not noteOp): a pure
     *  read, no usage recording, no side effects. */
    public static boolean writeOpAllowed(Context c) {
        try {
            android.app.AppOpsManager ao = (android.app.AppOpsManager)
                    c.getSystemService(Context.APP_OPS_SERVICE);
            if (ao == null) return false;
            return ao.checkOpNoThrow("android:write_sms",
                    android.os.Process.myUid(), c.getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            Log2.line(c, "appop self-check failed: " + t);
            return false;
        }
    }

    public static boolean readSmsGranted(Context c) {
        try {
            return c.checkSelfPermission(android.Manifest.permission.READ_SMS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the one-time shell provisioning is in place: the
     *  WRITE_SMS appop ALLOWED + READ_SMS granted. Gates the SMS/MMS
     *  sweep (deletePass phase 1/2 and all TestOps sms/mms writes) and
     *  refuses loudly when it is missing. v1.12.0: call-log handling
     *  has its OWN pair below — provisioning is per-type. */
    public static boolean isProvisioned(Context c) {
        return writeOpAllowed(c) && readSmsGranted(c);
    }

    public static String PROVISION_CMD =
            "adb shell appops set com.messages.keepfordays WRITE_SMS allow";

    // ---- v1.12.0 per-type provisioning: CALL LOG ----
    // Same shape as SMS: the write gate is an appop (OP_WRITE_CALL_LOG,
    // hidden from the public SDK, string-form checkOpNoThrow is the
    // supported self-check on API 29+) + the READ_CALL_LOG runtime
    // grant. The default-dialer role is the usual vehicle for setting
    // the appop; the app never holds it (same posture as SMS).

    /** OP_WRITE_CALL_LOG is hidden from the public SDK (no OPSTR
     *  constant); string form + checkOpNoThrow (a pure read). */
    public static boolean writeOpCallAllowed(Context c) {
        try {
            android.app.AppOpsManager ao = (android.app.AppOpsManager)
                    c.getSystemService(Context.APP_OPS_SERVICE);
            if (ao == null) return false;
            return ao.checkOpNoThrow("android:write_call_log",
                    android.os.Process.myUid(), c.getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            Log2.line(c, "appop self-check (call) failed: " + t);
            return false;
        }
    }

    public static boolean readCallLogGranted(Context c) {
        try {
            return c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the call sweep may run: WRITE_CALL_LOG appop ALLOWED
     *  + READ_CALL_LOG granted. Gates the call phase of deletePass and
     *  the call TestOps; refusing here SKIPS calls without touching
     *  the SMS/MMS sweep. */
    public static boolean isCallProvisioned(Context c) {
        return writeOpCallAllowed(c) && readCallLogGranted(c);
    }

    public static String PROVISION_CMD_CALL =
            "adb shell appops set com.messages.keepfordays WRITE_CALL_LOG allow";

    // ---- v1.8.2: thread-armed MMS seeding (panel path) ----

    /** Provisioned callers cannot allocate threads on this build (see
     *  BoundaryTestReceiver.mmsSeed) — MMS seeds render only with a
     *  thread id resolved once via shell and persisted here. BTEST_MMSSEED
     *  saves it whenever it runs with a thread; panel seeds use it. */
    public static long seedThreadId(Context c) {
        return p(c).getLong("seed_thread", -1L);
    }

    public static void setSeedThreadId(Context c, long id) {
        if (id > 0) {
            p(c).edit().putLong("seed_thread", id).commit();
            Log2.line(c, "seed thread ARMED: " + id
                    + " (panel MMS seeds will render in your messaging app)");
        }
    }

    // ---- v1.9.0 onboarding ----

    public static boolean onboarded(Context c) {
        return p(c).getBoolean("onboarded", false);
    }

    public static void setOnboarded(Context c) {
        p(c).edit().putBoolean("onboarded", true).commit();
        Log2.line(c, "onboarding complete/skipped — first-run flow dismissed");
    }

    /** Human-readable provisioning verdict for the panel + refusals.
     *  v1.12.0: per-type — one line per data type, each with its own
     *  fix command. */
    public static String provisionStatus(Context c) {
        boolean sop = writeOpAllowed(c);
        boolean srd = readSmsGranted(c);
        boolean sms = sop && srd;
        boolean cop = writeOpCallAllowed(c);
        boolean crd = readCallLogGranted(c);
        boolean call = cop && crd;
        return "provisioned: sms/mms " + (sms ? "YES" : "NO")
                + " (appop WRITE_SMS: " + (sop ? "ALLOWED" : "not allowed")
                + ", READ_SMS: " + (srd ? "granted" : "MISSING") + ")"
                + (sms ? "" : " — fix: " + PROVISION_CMD)
                + "\ncalls " + (call ? "YES" : "NO")
                + " (appop WRITE_CALL_LOG: " + (cop ? "ALLOWED" : "not allowed")
                + ", READ_CALL_LOG: " + (crd ? "granted" : "MISSING") + ")"
                + (call ? "" : " — fix: " + PROVISION_CMD_CALL);
    }

    // ---- last pass verdict (panel status) ----

    public static void setLastVerdict(Context c, String v) {
        p(c).edit().putString("last_verdict", v).commit();
    }

    public static String lastVerdict(Context c) {
        return p(c).getString("last_verdict", "(none yet)");
    }

    public static boolean scheduleEnabled(Context c) {
        return p(c).getBoolean("sched", false);
    }

    // ---- v1.5.5 schedule: daily at a configurable hour, one-shot chained ----
    // JobScheduler periodic jobs give no wall-clock control and no visible
    // next-run; a persisted ONE-SHOT job armed for the next occurrence of
    // the run hour (re-armed by RetentionJob at every fire) is deterministic
    // and inspectable. Caveat: an app force-stop suspends jobs until the app
    // is launched again (platform behavior) — the panel status shows it.

    public static int runHour(Context c) {
        int h = p(c).getInt("run_hour", 3);
        return (h < 0 || h > 23) ? 3 : h;
    }

    /** v1.10.2: minute granularity — the time picker picks HH:MM. */
    public static int runMinute(Context c) {
        int m = p(c).getInt("run_min", 0);
        return (m < 0 || m > 59) ? 0 : m;
    }

    static String fmtHM(int h, int m) {
        return String.format(java.util.Locale.US, "%02d:%02d", h, m);
    }

    public static void setRunTime(Context c, int h, int m) {
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            Log2.line(c, "run time REFUSED: " + h + ":" + m);
            return;
        }
        p(c).edit().putInt("run_hour", h).putInt("run_min", m).commit();
        Log2.line(c, "run time set to " + fmtHM(h, m));
        if (scheduleEnabled(c)) armNextRun(c);      // re-arm for the new time
    }

    public static void setRunHour(Context c, int h) {
        setRunTime(c, h, runMinute(c));
    }

    public static void setRunMinute(Context c, int m) {
        setRunTime(c, runHour(c), m);
    }

    /** Next wall-clock occurrence of the run time (local time), epoch ms. */
    public static long nextRunAt(Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, runHour(c));
        cal.set(java.util.Calendar.MINUTE, runMinute(c));
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1);
        }
        return cal.getTimeInMillis();
    }

    public static String fmtTime(long ms) {
        if (ms <= 0) return "(none)";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .format(new java.util.Date(ms));
    }

    /** Arms the one-shot persisted job for the next run hour.
     *  @return the armed-for epoch ms, or -1 on failure (loud). */
    public static long armNextRun(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) {
            Log2.line(c, "schedule arm REFUSED: no JobScheduler");
            return -1;
        }
        long at = nextRunAt(c);
        long delta = Math.max(60000L, at - System.currentTimeMillis());
        JobInfo b = new JobInfo.Builder(JOB_ID, new ComponentName(c, RetentionJob.class))
                .setMinimumLatency(delta)
                .setOverrideDeadline(delta + 2L * 3600000L)   // bound platform batching
                .setPersisted(true)
                .build();
        try {
            int rc = js.schedule(b);
            boolean ok = js.getPendingJob(JOB_ID) != null;
            Log2.line(c, "schedule armed for " + fmtTime(at) + " (rc=" + rc
                    + " pendingJob=" + ok + ")");
            if (ok) {
                p(c).edit().putLong("next_run_ms", at).commit();
                armAlarm(c, at);   // v1.1.3 hybrid: exact alarm + this job
            }
            return ok ? at : -1;
        } catch (Exception e) {
            Log2.line(c, "schedule arm FAILED (never-silent): " + e);
            return -1;
        }
    }

    // ---- v1.1.3 HYBRID SCHEDULE (exact alarm + persisted job) ----
    // The persisted job survives reboots and bounds worst-case catch-up
    // via its 2h override deadline, but deep doze can defer BOTH job
    // batching past the run hour (observed 2026-12-06: armed 03:00,
    // fired 10:01 at device wake). The exact alarm fires AT the run
    // instant even in doze. Whichever twin fires first runs the pass and
    // calls armNextRun, which REPLACES both pending triggers for today —
    // the other twin never double-runs.

    private static PendingIntent alarmPi(Context c) {
        return PendingIntent.getBroadcast(c, ALARM_RC,
                new Intent(c, AlarmReceiver.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void armAlarm(Context c, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            Log2.line(c, "alarm arm REFUSED: no AlarmManager");
            return;
        }
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmPi(c));
            Log2.line(c, "alarm armed for " + fmtTime(at));
        } catch (SecurityException se) {
            // exact-alarm grant unavailable on this build — the persisted
            // job chain still covers the run (loud, not fatal).
            Log2.line(c, "alarm arm refused (no exact-alarm grant): " + se);
        }
    }

    private static void cancelAlarm(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(alarmPi(c));
    }

    public static long armedForMs(Context c) {
        return p(c).getLong("next_run_ms", 0);
    }

    public static long lastFireMs(Context c) {
        return p(c).getLong("last_fire_ms", 0);
    }

    // ---- (legacy Wi-Fi precondition reads removed: a provisioned
    //      pass needs no screen, no Wi-Fi, no listener) ----

    public static void recordFire(Context c) {
        p(c).edit().putLong("last_fire_ms", System.currentTimeMillis()).commit();
    }

    /** Shared body of the v1.1.3 scheduled pass (job + exact-alarm twins):
     *  record fire, re-arm BOTH triggers for tomorrow BEFORE the pass (a
     *  failed run never orphans the chain), then run the provisioned
     *  pass. onDone (nullable) runs on the worker thread when the pass
     *  settles — RetentionJob reports jobFinished through it. */
    public static void runScheduledPass(final Context c, final Runnable onDone) {
        recordFire(c);
        armNextRun(c);      // chain tomorrow's run BEFORE the pass
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String verdict = deletePass(c, "job");
                    setLastVerdict(c, "job: " + verdict);
                    if (verdict.startsWith("SKIP")) {
                        notifyKind(c, "fail",
                                "Scheduled pass skipped — not provisioned",
                                verdict + " — no messages were deleted.");
                    } else {
                        // v1.11.0: scheduled-run SUCCESS is a preference
                        // (default OFF — no notification every day).
                        notifyKind(c, "sched_ok",
                                "Scheduled retention pass complete", verdict);
                    }
                } catch (Throwable t) {
                    Log2.line(c, "job crashed: " + t);
                } finally {
                    if (onDone != null) onDone.run();
                }
            }
        }).start();
    }

    /** Returns true if the requested schedule state is CONFIRMED on the platform. */
    public static boolean setSchedule(Context c, boolean on) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (on) {
            if (js == null) {
                Log2.line(c, "schedule ON refused: no JobScheduler");
                return false;
            }
            // prereq for an unattended run — refuse loudly BEFORE arming.
            // v1.8.0: provisioning replaces the a11y/shell-key checks; a
            // provisioned pass needs NO screen, NO Wi-Fi, NO WADB, so a
            // 03:00 run just runs. v1.12.0: provisioning is per-type —
            // the schedule needs AT LEAST ONE provisioned type; an
            // unprovisioned type is skipped (loudly) each pass.
            String broken = null;
            if (!isProvisioned(c) && !isCallProvisioned(c))
                broken = "not provisioned (" + PROVISION_CMD + " / "
                        + PROVISION_CMD_CALL + ")";
            else if (retentionDays(c) < MIN_DAYS) broken = "retention window below floor";
            if (broken != null) {
                Log2.line(c, "schedule ON REFUSED — " + broken + " (fix setup first)");
                return false;
            }
            p(c).edit().putBoolean("sched", true).commit();
            long at = armNextRun(c);
            return at > 0;
        } else {
            p(c).edit().putBoolean("sched", false).commit();
            if (js != null) js.cancel(JOB_ID);
            cancelAlarm(c);   // v1.1.3: kill the alarm twin too
            boolean gone = js == null || js.getPendingJob(JOB_ID) == null;
            Log2.line(c, "schedule OFF: pendingJob gone=" + gone);
            return gone;
        }
    }

    // ---- notifications ----

    static NotificationManager nm(Context c) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel("runs") == null) {
            nm.createNotificationChannel(new NotificationChannel(
                    "runs", "Retention runs", NotificationManager.IMPORTANCE_DEFAULT));
        }
        return nm;
    }

    public static void notify(Context c, String title, String text) {
        notify(c, title, text, false);
    }

    /** autoClear: the system removes the notification from the shade
     *  HA_REPLY_CLEAR_MS after posting (REPORT replies only). */
    public static void notify(Context c, String title, String text, boolean autoClear) {
        NotificationManager nm = nm(c);
        if (nm == null) return;
        String t = text.length() > 300 ? text.substring(0, 300) + "…" : text;
        Notification.Builder b = new Notification.Builder(c, "runs")
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .setContentTitle(title)
                .setContentText(t)
                .setStyle(new Notification.BigTextStyle().bigText(text));
        if (autoClear) b.setTimeoutAfter(HA_REPLY_CLEAR_MS);
        nm.notify(2001, b.build());
    }

    // ---- v1.11.0 notification preferences ----
    // Kinds: sched_ok (scheduled-run success — DEFAULT OFF, no daily
    // noise), run_ok (manual/broadcast success), fail (failures &
    // refusals), test (TestOps verdicts).

    public static boolean notifEnabled(Context c, String kind) {
        if ("sched_ok".equals(kind)) return p(c).getBoolean("n_sched_ok", false);
        return p(c).getBoolean("n_" + kind, true);
    }

    public static void setNotifEnabled(Context c, String kind, boolean on) {
        p(c).edit().putBoolean("n_" + kind, on).commit();
        Log2.line(c, "notification pref '" + kind + "' = " + on);
    }

    /** Posts only when the scenario's notification preference allows;
     *  suppressed posts are logged (never silently dropped overall). */
    public static void notifyKind(Context c, String kind, String title, String text) {
        if (notifEnabled(c, kind)) {
            // v1.1.3: REPORT replies ("ha") auto-clear shortly after the
            // companion sensor has read them — see HA_REPLY_CLEAR_MS.
            notify(c, title, text, "ha".equals(kind));
        } else {
            Log2.line(c, "notification suppressed by prefs: " + title);
        }
    }

    /** v1.1.0: machine-parseable one-line state for the HA REPORT action.
     *  Format contract lives in the repo README — change both together.
     *  Posted as notification kind "ha" (n_ha defaults ON via the generic
     *  branch in notifEnabled — no dedicated pref branch needed). */
    public static String haStateString(Context c) {
        StringBuilder s = new StringBuilder("kfd_state");
        String ver;
        try {
            ver = c.getPackageManager()
                   .getPackageInfo(PKG_SELF, 0).versionName;
        } catch (Throwable t) { ver = "?"; }
        s.append(" ver=").append(ver);
        s.append(" window=").append(retentionDays(c)).append('d');
        boolean on = scheduleEnabled(c);
        s.append(" schedule=").append(on ? "ON" : "OFF");
        s.append(" run=");
        if (on) {
            s.append(fmtHM(runHour(c), runMinute(c)));
            long at = armedForMs(c);
            s.append(" next=").append(at > 0 ? fmtTime(at) : "-");
        } else {
            s.append("- next=-");
        }
        boolean sms = isProvisioned(c);
        boolean call = isCallProvisioned(c);
        s.append(" provisioned=")
         .append(sms && call ? "sms+calls" : sms ? "sms" : call ? "calls" : "none");
        String v = lastVerdict(c);
        s.append(" verdict=\"").append(v == null ? "" : v.replace("\"", "'")).append('"');
        String flt = addrFilter(c);   // v1.2.0: token-safe (validated no-ws/comma)
        s.append(" filter=").append(flt.length() == 0 ? "none" : flt);
        int[] t = todayCounts(c);   // v1.1.2: today=sms/mms/calls (local day)
        s.append(" today=").append(t[0]).append('/').append(t[1]).append('/').append(t[2]);
        s.append(" ops=run_retention,report,set_window,commit_window,"
                + "set_filter,commit_filter,set_schedule,set_run_time,set_key");
        return s.toString();
    }

    // ---- v1.1.0 HA window arm/commit (never applied without COMMIT) ----

    public static long PENDING_WINDOW_TTL_MS = 10 * 60 * 1000L;

    public static void armWindowPending(Context c, int days) {
        long exp = System.currentTimeMillis() + PENDING_WINDOW_TTL_MS;
        p(c).edit().putInt("ha_pending_days", days)
              .putLong("ha_pending_exp", exp).commit();
        Log2.line(c, "ha: SET_WINDOW ARMED old=" + retentionDays(c)
                + "d new=" + days + "d — send COMMIT_WINDOW within 10m");
    }

    public static int pendingWindowDays(Context c) {
        return p(c).getInt("ha_pending_days", -1);
    }

    public static long pendingWindowExp(Context c) {
        return p(c).getLong("ha_pending_exp", 0L);
    }

    public static void clearWindowPending(Context c) {
        p(c).edit().remove("ha_pending_days").remove("ha_pending_exp").commit();
    }

    // ---- v1.1.2 per-day deletion counters (kfd_state today=) ----
    // App-local calendar day; lazily resets when the date rolls over.

    static String todayKey() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(new java.util.Date());
    }

    static int[] todayCounts(Context c) {
        if (!todayKey().equals(p(c).getString("today_date", "")))
            return new int[]{0, 0, 0};
        return new int[]{p(c).getInt("today_sms", 0),
                         p(c).getInt("today_mms", 0),
                         p(c).getInt("today_calls", 0)};
    }

    static void recordDeletions(Context c, int sms, int mms, int calls) {
        android.content.SharedPreferences.Editor e = p(c).edit();
        String d = todayKey();
        boolean roll = !d.equals(p(c).getString("today_date", ""));
        e.putString("today_date", d);
        e.putInt("today_sms", (roll ? 0 : p(c).getInt("today_sms", 0)) + sms);
        e.putInt("today_mms", (roll ? 0 : p(c).getInt("today_mms", 0)) + mms);
        e.putInt("today_calls", (roll ? 0 : p(c).getInt("today_calls", 0)) + calls);
        e.commit();
    }

    // ---- counts (plain READ_SMS — no role needed; do not regress) ----

    public static int countRows(Context c, Uri uri, String sel, String[] args) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri, new String[]{"_id"}, sel, args, null);
            return cur == null ? -1 : cur.getCount();
        } catch (Throwable t) {
            Log2.line(c, "query " + uri + " failed: " + t);
            return -2;
        } finally {
            if (cur != null) cur.close();
        }
    }

    // ---- the delete pass (provisioned; re-query = truth) ----

    /** SYNCHRONOUS — call off the UI thread. Requires per-type
     *  provisioning (v1.12.0): the SMS/MMS sweep runs when the
     *  WRITE_SMS appop + READ_SMS pair is in place, the call sweep when
     *  WRITE_CALL_LOG + READ_CALL_LOG is; an unprovisioned type is
     *  SKIPPED loudly (named in the verdict) and never blocks the
     *  other. Refuses outright only when NEITHER type is provisioned.
     *  Works screen-off, locked, no Wi-Fi — nothing but the providers
     *  is touched. MMS date is SECONDS; SMS and CallLog dates are
     *  MILLISECONDS. */
    public static String deletePass(Context c, String source) {
        boolean smsOk = isProvisioned(c);
        boolean callOk = isCallProvisioned(c);
        if (!smsOk && !callOk) {
            String res = "SKIP: NOT PROVISIONED — " + provisionStatus(c)
                    + " ; nothing deleted";
            Log2.line(c, "pass(" + source + "): " + res);
            return res;
        }
        int days = retentionDays(c);
        // v1.1.0: cutoff is snapshotted — HA window changes mid-pass apply NEXT pass
        long cutMs = System.currentTimeMillis() - days * DAY_MS;
        String smsCut = String.valueOf(cutMs);
        String mmsCut = String.valueOf(cutMs / 1000L);
        // v1.2.0 deletion scope: appended to EVERY where clause below —
        // counts, chunked select/delete, and the raw sweeps alike. If a
        // scoped clause ever throws, that table's sweep stops and the
        // error is reported; the code NEVER falls back to the unscoped
        // date-only delete. A narrowed pass fails CLOSED, never wider.
        String f = addrFilter(c);
        boolean scoped = f.length() > 0;
        String like = scoped ? likePattern(f) : null;
        String ESC = " LIKE ?";   // v1.2.1: bare-digit pattern, no escapes needed
        String smsSel = "date < ?" + (scoped
                ? " AND " + digitsExpr("address") + ESC : "");
        String[] smsArgs = scoped ? new String[]{smsCut, like}
                                  : new String[]{smsCut};
        // MMS has NO address column (live-proven) — recipients live in
        // the per-message addr subtable; any addr row matching = a
        // participant (FROM/TO/CC alike).
        String mmsSel = "date < ?" + (scoped
                ? " AND _id IN (SELECT msg_id FROM addr WHERE "
                        + digitsExpr("address") + ESC + ")" : "");
        String[] mmsArgs = scoped ? new String[]{mmsCut, like}
                                  : new String[]{mmsCut};
        // CallLog: match both the display number and the E.164
        // normalized form; NULL normalized rows fall to number.
        String callSel = "date < ?" + (scoped
                ? " AND (" + digitsExpr("number") + ESC + " OR "
                        + digitsExpr("normalized_number") + ESC + ")" : "");
        String[] callArgs = scoped ? new String[]{smsCut, like, like}
                                   : new String[]{smsCut};
        Log2.line(c, "pass(" + source + "): provisioned mode (per-type;"
                + " sms=" + (smsOk ? "yes" : "SKIP") + " calls="
                + (callOk ? "yes" : "SKIP") + "; role NOT held) N=" + days
                + "d cutoff(ms)=" + smsCut
                + (scoped ? " scope='" + f + "'" : " scope=all"));

        String err = null;
        StringBuilder skip = new StringBuilder();

        // ---- SMS/MMS sweep (unchanged policy; gated on smsOk) ----
        int smsDel = 0, mmsDel = 0;
        long[] smsOut = new long[]{0, 0, 0};
        long[] mmsOut = new long[]{0, 0, 0};
        int smsBefore = 0, mmsBefore = 0, smsAfter = 0, mmsAfter = 0;
        int smsRaw = 0, mmsRaw = 0;
        if (smsOk) {
            // PHASE 1 — VISIBLE rows (restricted view): chunked _id
            // deletes. Bounded 500-row batches keep Google Messages'
            // bugle_db reconciliation smooth for real (default-app-
            // created) rows.
            smsBefore = countRows(c, Telephony.Sms.CONTENT_URI, smsSel, smsArgs);
            mmsBefore = countRows(c, Telephony.Mms.CONTENT_URI, mmsSel, mmsArgs);
            if (smsBefore > 0) {
                smsOut = chunkedDelete(c, Telephony.Sms.CONTENT_URI, smsSel,
                        smsArgs, smsBefore);
                if (smsOut[2] != 0) err = "sms batches:" + smsOut[2];
            }
            if (mmsBefore > 0) {
                mmsOut = chunkedDelete(c, Telephony.Mms.CONTENT_URI, mmsSel,
                        mmsArgs, mmsBefore);
                if (mmsOut[2] != 0) err = (err == null ? "" : err + "; ")
                        + "mms batches:" + mmsOut[2];
            }

            // PHASE 2 — INVISIBLE leftovers: the restricted view hides
            // rows created by non-default callers (self-seeded test
            // rows and the mirror class), and it can LIE — count-before
            // said "nothing" while hundreds of rows existed (live
            // 2026-11-06, the "nothing older than 30d" false verdict).
            // The DELETE path hits the base table UNFILTERED, so an
            // unconditional raw WHERE sweep per table removes what
            // phase 1 could not see. Delete return values are the
            // truth; ret 0 = genuinely nothing. (With a scope set the
            // sweep carries the SAME scoped clause — never an unscoped
            // fallback: fail-closed.)
            try {
                smsRaw = c.getContentResolver().delete(Telephony.Sms.CONTENT_URI,
                        smsSel, smsArgs);
            } catch (Throwable t) {
                err = (err == null ? "" : err + "; ")
                        + "sms raw sweep threw: " + t.getMessage();
            }
            try {
                mmsRaw = c.getContentResolver().delete(Telephony.Mms.CONTENT_URI,
                        mmsSel, mmsArgs);
            } catch (Throwable t) {
                err = (err == null ? "" : err + "; ")
                        + "mms raw sweep threw: " + t.getMessage();
            }
            smsAfter = countRows(c, Telephony.Sms.CONTENT_URI, smsSel, smsArgs);
            mmsAfter = countRows(c, Telephony.Mms.CONTENT_URI, mmsSel, mmsArgs);
            smsDel = (smsBefore - smsAfter) + smsRaw;
            mmsDel = (mmsBefore - mmsAfter) + mmsRaw;
        } else {
            skip.append("; sms/mms SKIPPED — not provisioned (").append(PROVISION_CMD).append(')');
        }

        // ---- v1.12.0 CALL HISTORY sweep (same policy; gated on
        //      callOk; voicemail rows included — they live in the same
        //      table under the same date semantics) ----
        int callDel = 0;
        long[] callOut = new long[]{0, 0, 0};
        int callRaw = 0;
        int callBefore = 0, callAfter = 0;
        if (callOk) {
            callBefore = countRows(c,
                    android.provider.CallLog.Calls.CONTENT_URI,
                    callSel, callArgs);
            if (callBefore > 0) {
                callOut = chunkedDelete(c,
                        android.provider.CallLog.Calls.CONTENT_URI,
                        callSel, callArgs, callBefore);
                if (callOut[2] != 0) err = (err == null ? "" : err + "; ")
                        + "call chunk select:" + callOut[2];
            }
            // raw sweep — same invisible-leftover rationale as SMS/MMS.
            try {
                callRaw = c.getContentResolver().delete(
                        android.provider.CallLog.Calls.CONTENT_URI,
                        callSel, callArgs);
            } catch (Throwable t) {
                err = (err == null ? "" : err + "; ")
                        + "call raw sweep threw: " + t.getMessage();
            }
            int callAfterLocal = countRows(c,
                    android.provider.CallLog.Calls.CONTENT_URI,
                    callSel, callArgs);
            callAfter = callAfterLocal;
            callDel = (callBefore - callAfter) + callRaw;
        } else {
            skip.append("; calls SKIPPED — not provisioned (")
                    .append(PROVISION_CMD_CALL).append(')');
        }

        String res;
        if (smsDel <= 0 && mmsDel <= 0 && callDel <= 0) {
            // honest: BOTH the visible pass and the raw sweep found
            // nothing — the restricted view no longer gates the verdict.
            // Errors ride along (a scoped clause that threw must read as
            // an error, not as a clean "nothing matched").
            res = "nothing older than " + days + "d"
                    + (scoped ? " matching '" + f + "'" : "")
                    + (err == null ? "" : "; errors: " + err)
                    + " — nothing deleted";
        } else {
            // totals lead: the notification reads "deleted N sms and M
            // mms and K calls"; the phase decomposition stays in
            // events.log for forensics.
            Log2.line(c, "pass detail: visible pass sms " + (smsBefore - smsAfter)
                    + " / mms " + (mmsBefore - mmsAfter) + " / calls "
                    + (callBefore - callAfter)
                    + "; raw sweep sms " + smsRaw + " / mms " + mmsRaw
                    + " / calls " + callRaw + "; batches " + smsOut[0]
                    + "/" + mmsOut[0] + "/" + callOut[0]);
            res = "deleted " + smsDel + " sms and " + mmsDel + " mms and "
                    + callDel + " calls older than " + days + "d"
                    + (scoped ? " matching '" + f + "'" : "")
                    + (err == null ? "" : "; errors: " + err);
        }
        res = res + skip;
        Log2.line(c, "pass: " + res);
        recordDeletions(c, smsDel, mmsDel, callDel);   // v1.1.2 today= counters
        if (err != null) {
            notifyKind(c, "fail", "Retention pass — errors", res);
        }
        return res;
    }

    /** v1.5.3: deletes rows matching sel in CHUNK-row _id batches (oldest
     *  first). Returns {batchesUsed, totalRet, failedBatches}. A batch that
     *  throws or deletes 0 while rows remain is logged and ENDS the sweep
     *  (never spin on a poisoned batch); the caller's re-query is truth. */
    static final int DEL_CHUNK = 500;

    static long[] chunkedDelete(Context c, android.net.Uri uri, String sel,
                                String[] args, int totalRows) {
        long batches = 0, retTotal = 0, failed = 0;
        int maxBatches = totalRows / DEL_CHUNK + 4;
        while (batches < maxBatches) {
            android.database.Cursor cur = null;
            StringBuilder ids = new StringBuilder();
            int n = 0;
            try {
                // v1.1.2: NO LIMIT in the sort order — the CallLog provider
                // on this build rejects it ("Invalid token LIMIT"), which
                // silently killed the chunked path for calls. The cursor is
                // lazy; reading DEL_CHUNK rows then closing is equivalent.
                cur = c.getContentResolver().query(uri, new String[]{"_id"},
                        sel, args, "date ASC, _id ASC");
                while (cur != null && cur.moveToNext() && n < DEL_CHUNK) {
                    if (n > 0) ids.append(',');
                    ids.append(cur.getLong(0));
                    n++;
                }
            } catch (Throwable t) {
                Log2.line(c, "chunk select failed: " + t);
                failed++;
                break;
            } finally {
                if (cur != null) cur.close();
            }
            if (n == 0) break;                       // nothing left
            try {
                int r = c.getContentResolver().delete(uri,
                        sel + " AND _id IN (" + ids + ")", args);
                batches++;
                if (r == 0) {                        // poisoned batch — stop, don't spin
                    Log2.line(c, "chunk batch " + batches + " deleted 0 of " + n
                            + " selected — stopping this table's sweep");
                    failed++;
                    break;
                }
                retTotal += r;
            } catch (Throwable t) {
                Log2.line(c, "chunk batch " + (batches + 1) + " threw: " + t
                        + " — stopping this table's sweep");
                failed++;
                break;
            }
        }
        return new long[]{batches, retTotal, failed};
    }
}
