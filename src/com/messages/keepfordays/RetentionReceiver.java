package com.messages.keepfordays;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Two triggers, one transport (v1.8.0 provisioned mode), plus the
 *  v1.1.0 HA MANAGEMENT COMMANDS:
 *
 *  1. RUN_RETENTION (in the intent-filter): Home Assistant companion
 *     fires action com.messages.keepfordays.action.RUN_RETENTION with
 *     extra key = <shared secret set in the panel>. Wrong/missing key
 *     or unconfigured key = refused and logged, never silent. Runs the
 *     provider pass DIRECTLY — no role flips, no a11y, no WADB.
 *
 *  1b. v1.1.0 management actions (all in the intent-filter, all gated
 *     by the SAME shared key via gate(), all refusing loudly to
 *     events.log ONLY — never a notification, so a hostile local app
 *     cannot spam the shade with wrong-key broadcasts):
 *       REPORT        — posts the machine-parseable kfd_state
 *                       notification (the phone→HA feedback channel).
 *       SET_SCHEDULE  — on:true/false, toggles the daily schedule.
 *       SET_RUN_TIME  — h/m, sets the daily run time (re-arms if ON).
 *       SET_WINDOW    — days; increases apply immediately, reductions
 *                       only ARM (10-min expiry, prefs-side).
 *       COMMIT_WINDOW — applies an armed reduction (never without).
 *       SET_FILTER    — v1.2.0: val limits deletions to numbers
 *                       containing it; empty val clears. Setting a scope
 *                       from none applies immediately; clear/change only
 *                       ARMS (widening = un-protecting sheltered rows).
 *       COMMIT_FILTER — applies an armed scope change (never without).
 *       SET_KEY       — rotates the shared key (bootstrap is app-side).
 *     Extras are dual-typed (Integer or numeric-String, Boolean or
 *     true/false-String): the companion sends typed extras, adb -e
 *     sends Strings. Optional seq extra = replay guard. Provisioning
 *     is REPORT-only — it physically requires shell and is never
 *     HA-exposed. The app stays fully offline (no INTERNET permission).
 *
 *  2. RUN_PASS (explicit-component broadcast — NOT in the intent-filter;
 *     adb/orchestrator use):
 *       am broadcast --user 0 -n com.messages.keepfordays/.RetentionReceiver
 *         -a com.messages.keepfordays.action.RUN_PASS
 *     No key extra. Runs Ops.deletePass directly.
 *
 *  Both triggers gate on Ops provisioning (v1.12.0 per-type: the
 *  WRITE_SMS appop + READ_SMS pair and/or the WRITE_CALL_LOG appop +
 *  READ_CALL_LOG pair — a pass runs if AT LEAST ONE type is
 *  provisioned; the unprovisioned type is skipped loudly by
 *  Ops.deletePass). Without provisioning, provider DELETE is a SILENT
 *  no-op at the provider — so the trigger layer refuses LOUDLY before
 *  trying (the silent no-op is invisible without the app-side gate +
 *  re-query).
 *
 *  v1.1.9–v1.7.x history: RUN_PASS used to require a SHELL-GRANTED role
 *  (flip-archiver first, flip-messages after; SHELL_HANDBACK_PENDING).
 *  That whole machinery is gone — the appop IS the write privilege
 *  (live-verified on GOS/A17, probe A/B 2026-11-06).
 */
public class RetentionReceiver extends BroadcastReceiver {

    public static final String ACTION_RUN =
            "com.messages.keepfordays.action.RUN_RETENTION";
    public static final String ACTION_PASS =
            "com.messages.keepfordays.action.RUN_PASS";
    public static final String ACTION_REPORT =
            "com.messages.keepfordays.action.REPORT";
    public static final String ACTION_SET_SCHEDULE =
            "com.messages.keepfordays.action.SET_SCHEDULE";
    public static final String ACTION_SET_RUN_TIME =
            "com.messages.keepfordays.action.SET_RUN_TIME";
    public static final String ACTION_SET_WINDOW =
            "com.messages.keepfordays.action.SET_WINDOW";
    public static final String ACTION_COMMIT_WINDOW =
            "com.messages.keepfordays.action.COMMIT_WINDOW";
    public static final String ACTION_SET_FILTER =
            "com.messages.keepfordays.action.SET_FILTER";
    public static final String ACTION_COMMIT_FILTER =
            "com.messages.keepfordays.action.COMMIT_FILTER";
    public static final String ACTION_SET_KEY =
            "com.messages.keepfordays.action.SET_KEY";

    @Override
    public void onReceive(final Context context, final Intent intent) {
        final String action = intent == null ? null : intent.getAction();
        if (ACTION_PASS.equals(action)) {
            runPass(context, "broadcast");
            return;
        }
        final String tag = haTag(action);
        if (tag == null) return;
        final PendingResult pr = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (gate(context, tag, intent) != null) return;
                    if (!ACTION_RUN.equals(action)
                            && seqGuard(context, intent) != null) return;
                    if (ACTION_RUN.equals(action)) {
                        Log2.line(context, "ha: key OK — running provisioned pass");
                        doPass(context, "ha");
                    } else if (ACTION_REPORT.equals(action)) {
                        report(context);
                    } else if (ACTION_SET_SCHEDULE.equals(action)) {
                        setSchedule(context, intent);
                    } else if (ACTION_SET_RUN_TIME.equals(action)) {
                        setRunTime(context, intent);
                    } else if (ACTION_SET_WINDOW.equals(action)) {
                        setWindow(context, intent);
                    } else if (ACTION_COMMIT_WINDOW.equals(action)) {
                        commitWindow(context, intent);
                    } else if (ACTION_SET_FILTER.equals(action)) {
                        setFilter(context, intent);
                    } else if (ACTION_COMMIT_FILTER.equals(action)) {
                        commitFilter(context, intent);
                    } else if (ACTION_SET_KEY.equals(action)) {
                        setKey(context, intent);
                    }
                } catch (Throwable t) {
                    Log2.line(context, "ha crashed: " + t);
                } finally {
                    pr.finish();
                }
            }
        }).start();
    }

    /** Action-string → short log tag, or null when not an HA action. */
    private static String haTag(String action) {
        if (ACTION_RUN.equals(action)) return "RUN";
        if (ACTION_REPORT.equals(action)) return "REPORT";
        if (ACTION_SET_SCHEDULE.equals(action)) return "SET_SCHEDULE";
        if (ACTION_SET_RUN_TIME.equals(action)) return "SET_RUN_TIME";
        if (ACTION_SET_WINDOW.equals(action)) return "SET_WINDOW";
        if (ACTION_COMMIT_WINDOW.equals(action)) return "COMMIT_WINDOW";
        if (ACTION_SET_FILTER.equals(action)) return "SET_FILTER";
        if (ACTION_COMMIT_FILTER.equals(action)) return "COMMIT_FILTER";
        if (ACTION_SET_KEY.equals(action)) return "SET_KEY";
        return null;
    }

    /** Shared-secret gate for HA actions. Returns null when OK; otherwise
     *  logs the loud refusal (events.log only — never a notification, so a
     *  hostile local app cannot spam the shade with wrong-key broadcasts)
     *  and returns the reason. Key values are NEVER logged. */
    private static String gate(Context c, String tag, Intent i) {
        String want = Ops.haKey(c);
        if (want.length() == 0) {
            Log2.line(c, "ha: " + tag + " refused — no key configured in the panel");
            return "no key configured";
        }
        Object gv = extra(i, "key");
        String got = gv instanceof String ? (String) gv : null;
        if (got == null) {
            Log2.line(c, "ha: " + tag + " REFUSED — no key extra");
            return "no key extra";
        }
        if (!want.equals(got)) {
            Log2.line(c, "ha: " + tag + " REFUSED — key mismatch");
            return "key mismatch";
        }
        return null;
    }

    /** Optional replay guard. Returns an error string when the intent's
     *  seq (if any) is stale; otherwise persists the new seq. Absent seq
     *  = no guard. */
    private static String seqGuard(Context c, Intent i) {
        Integer seq = intExtra(i, "seq");
        if (seq == null) return null;
        int last = Ops.p(c).getInt("ha_seq", -1);
        if (seq <= last) {
            Log2.line(c, "ha: stale seq " + seq + " (last " + last + ") — REFUSED");
            return "stale seq";
        }
        Ops.p(c).edit().putInt("ha_seq", seq).commit();
        return null;
    }

    /** The HA companion does not strip whitespace after commas in
     *  intent_extras, so a "key:K, h:5" command delivers later pairs under
     *  names like " h" (leading space). Look extras up by trimmed key so
     *  both the canonical "key:K,h:5" and the spacey "key:K, h:5" format
     *  work. Returns null when absent. */
    private static Object extra(Intent i, String name) {
        Bundle x = i.getExtras();
        if (x == null) return null;
        Object v = x.get(name);
        if (v != null) return v;
        for (String k : x.keySet()) {
            if (k != null && name.equals(k.trim())) return x.get(k);
        }
        return null;
    }

    /** Companion sends bare numbers as Integer; adb -e sends Strings. */
    private static Integer intExtra(Intent i, String name) {
        Object v = extra(i, name);
        if (v instanceof Integer) return (Integer) v;
        if (v instanceof String) {
            try { return Integer.valueOf(((String) v).trim()); }
            catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    private static Boolean boolExtra(Intent i, String name) {
        Object v = extra(i, name);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static String strExtra(Intent i, String name) {
        Object v = extra(i, name);
        return v instanceof String ? (String) v : null;
    }

    // ---- v1.1.0 management-command handlers (small, static, gated) ----

    /** REPORT: post the machine-parseable state notification (kind "ha"). */
    private static void report(Context context) {
        String st = Ops.haStateString(context);
        Log2.line(context, "ha: REPORT -> " + st);
        Ops.notifyKind(context, "ha", "KFD state", st);
    }

    private static void setSchedule(final Context context, final Intent intent) {
        Boolean on = boolExtra(intent, "on");
        if (on == null) {
            Log2.line(context, "ha: SET_SCHEDULE REFUSED — missing/invalid 'on' extra");
            Ops.setLastVerdict(context, "ha: SET_SCHEDULE refused — bad 'on'");
            return;
        }
        boolean cur = Ops.scheduleEnabled(context);
        if (cur == on) {
            Log2.line(context, "ha: SET_SCHEDULE no-op (already " + (on ? "ON" : "OFF") + ")");
            Ops.notifyKind(context, "ha", "KFD schedule",
                    "no-op: schedule already " + (on ? "ON" : "OFF"));
            return;
        }
        boolean ok = Ops.setSchedule(context, on);
        // setSchedule logs its own refusals (no JobScheduler / prereqs broken)
        Log2.line(context, "ha: SET_SCHEDULE " + (ok ? "APPLIED" : "REFUSED")
                + " old=" + (cur ? "ON" : "OFF") + " new=" + (on ? "ON" : "OFF"));
        Ops.notifyKind(context, "ha", "KFD schedule",
                (ok ? "schedule " : "schedule REFUSED — ") + (on ? "ON" : "OFF")
                + (ok ? ("; next run " + (Ops.armedForMs(context) > 0
                        ? Ops.fmtTime(Ops.armedForMs(context)) : "-")) : ""));
        Ops.setLastVerdict(context, "ha: schedule " + (ok ? (on ? "ON" : "OFF") : "REFUSED"));
    }

    private static void setRunTime(final Context context, final Intent intent) {
        Integer h = intExtra(intent, "h"), m = intExtra(intent, "m");
        if (h == null || m == null || h < 0 || h > 23 || m < 0 || m > 59) {
            Log2.line(context, "ha: SET_RUN_TIME REFUSED — h/m missing or out of range");
            Ops.setLastVerdict(context, "ha: SET_RUN_TIME refused — bad h/m");
            return;
        }
        int oh = Ops.runHour(context), om = Ops.runMinute(context);
        Ops.setRunTime(context, h, m);            // persists + logs (re-arms if ON)
        String rearm = "schedule OFF (no re-arm)";
        if (Ops.scheduleEnabled(context)) {
            long at = Ops.armedForMs(context);    // setRunTime re-armed; pref is truth
            rearm = "re-armed for " + (at > 0 ? Ops.fmtTime(at) : "?");
        }
        Log2.line(context, "ha: SET_RUN_TIME APPLIED old="
                + String.format("%02d:%02d", oh, om) + " new="
                + String.format("%02d:%02d", h, m) + "; " + rearm);
        Ops.notifyKind(context, "ha", "KFD run time",
                String.format("run time %02d:%02d (was %02d:%02d)", h, m, oh, om));
        Ops.setLastVerdict(context, "ha: run time "
                + String.format("%02d:%02d", h, m));
    }

    private static void setWindow(final Context context, final Intent intent) {
        Integer days = intExtra(intent, "days");
        if (days == null) {
            Log2.line(context, "ha: SET_WINDOW REFUSED — missing/non-numeric 'days'");
            Ops.setLastVerdict(context, "ha: SET_WINDOW refused — bad days");
            return;
        }
        if (days < Ops.MIN_DAYS || days > Ops.MAX_DAYS) {
            Log2.line(context, "ha: SET_WINDOW REFUSED — " + days
                    + "d outside [" + Ops.MIN_DAYS + "," + Ops.MAX_DAYS + "]");
            Ops.setLastVerdict(context, "ha: SET_WINDOW refused — out of range");
            return;
        }
        int cur = Ops.retentionDays(context);
        if (days == cur) {
            Log2.line(context, "ha: SET_WINDOW no-op (already " + cur + "d)");
            Ops.notifyKind(context, "ha", "KFD window",
                    "no-op: window already " + cur + "d");
            return;
        }
        if (days >= cur) {                       // loosening — no deletion risk
            Ops.setRetentionDays(context, days); // re-checks the range guard
            Ops.clearWindowPending(context);
            Log2.line(context, "ha: SET_WINDOW APPLIED old=" + cur + "d new=" + days + "d");
            Ops.notifyKind(context, "ha", "KFD window",
                    "window set " + cur + "d -> " + days + "d");
            Ops.setLastVerdict(context, "ha: window " + days + "d");
            return;
        }
        // REDUCTION — arm only; COMMIT_WINDOW applies (the lethal knob:
        // two-step with a 10-minute expiry, never a one-broadcast change)
        Ops.armWindowPending(context, days);
        Ops.notifyKind(context, "ha", "KFD window ARMED",
                "reduction " + cur + "d -> " + days + "d ARMED — send COMMIT_WINDOW"
                + " within 10 minutes; nothing changed yet");
        Ops.setLastVerdict(context, "ha: window reduction " + cur + "d->"
                + days + "d ARMED (not applied)");
    }

    private static void commitWindow(final Context context, final Intent intent) {
        int pending = Ops.pendingWindowDays(context);
        long exp = Ops.pendingWindowExp(context);
        if (pending < Ops.MIN_DAYS || exp <= System.currentTimeMillis()) {
            Ops.clearWindowPending(context);
            Log2.line(context, "ha: COMMIT_WINDOW REFUSED — "
                    + (pending < Ops.MIN_DAYS ? "nothing armed" : "armed value expired"));
            Ops.setLastVerdict(context, "ha: COMMIT refused — "
                    + (pending < Ops.MIN_DAYS ? "nothing armed" : "expired"));
            return;
        }
        Integer echo = intExtra(intent, "days");
        if (echo != null && echo.intValue() != pending) {
            Log2.line(context, "ha: COMMIT_WINDOW REFUSED — echo " + echo
                    + "d != armed " + pending + "d");
            Ops.setLastVerdict(context, "ha: COMMIT refused — echo mismatch");
            return;
        }
        int cur = Ops.retentionDays(context);
        Ops.setRetentionDays(context, pending);   // range guard re-checked
        Ops.clearWindowPending(context);
        Log2.line(context, "ha: COMMIT_WINDOW APPLIED old=" + cur + "d new="
                + pending + "d (takes effect next pass; running passes snapshotted)");
        Ops.notifyKind(context, "ha", "KFD window",
                "window set " + cur + "d -> " + pending + "d (next pass)");
        Ops.setLastVerdict(context, "ha: window " + pending + "d");
    }

    /** v1.2.0 SET_FILTER: val = the substring a participant's number must
     *  contain for the pass to delete it (1-32 chars, no comma/colon/
     *  whitespace — the transport's delimiters); absent/empty val clears.
     *  Setting a scope from none = pure narrowing, applies immediately.
     *  Clearing, or switching scopes, WIDENS what the next pass may
     *  delete (it un-protects rows the old scope sheltered) — those only
     *  ARM; COMMIT_FILTER applies. Same doctrine as window reductions. */
    private static void setFilter(final Context context, final Intent intent) {
        String val = strExtra(intent, "val");
        String bad = Ops.checkFilterFormat(val);
        if (bad != null) {
            Log2.line(context, "ha: SET_FILTER REFUSED — " + bad);
            Ops.setLastVerdict(context, "ha: SET_FILTER refused — format");
            return;
        }
        val = val == null ? "" : Ops.digitsOnly(val);   // v1.2.1: canonical bare digits
        String cur = Ops.addrFilter(context);
        if (val.equals(cur)) {
            Log2.line(context, "ha: SET_FILTER no-op (scope unchanged)");
            Ops.notifyKind(context, "ha", "KFD scope",
                    cur.length() == 0 ? "no-op: no scope set"
                                      : "no-op: scope already '" + cur + "'");
            return;
        }
        if (cur.length() == 0) {                 // narrowing — apply now
            Ops.setAddrFilter(context, val);
            Ops.clearFilterPending(context);
            Log2.line(context, "ha: SET_FILTER APPLIED scope='" + val + "'");
            Ops.notifyKind(context, "ha", "KFD scope",
                    "deletion scope set: only numbers containing '" + val
                            + "' are deleted; everything else is kept");
            Ops.setLastVerdict(context, "ha: scope '" + val + "'");
            return;
        }
        // widening (clear or change) — arm only; COMMIT_FILTER applies
        Ops.armFilterPending(context, val);
        Ops.notifyKind(context, "ha", "KFD scope ARMED",
                "scope change '" + cur + "' -> "
                        + (val.length() == 0 ? "(none)" : "'" + val + "'")
                        + " ARMED — send COMMIT_FILTER within 10 minutes;"
                        + " nothing changed yet");
        Ops.setLastVerdict(context, "ha: scope change ARMED (not applied)");
    }

    private static void commitFilter(final Context context, final Intent intent) {
        String pending = Ops.pendingFilterVal(context);
        long exp = Ops.pendingFilterExp(context);
        if (pending == null || exp <= System.currentTimeMillis()) {
            Ops.clearFilterPending(context);
            Log2.line(context, "ha: COMMIT_FILTER REFUSED — "
                    + (pending == null ? "nothing armed" : "armed value expired"));
            Ops.setLastVerdict(context, "ha: COMMIT refused — "
                    + (pending == null ? "nothing armed" : "expired"));
            return;
        }
        String echo = strExtra(intent, "val");
        if (echo != null && !Ops.digitsOnly(echo).equals(pending)) {
            Log2.line(context, "ha: COMMIT_FILTER REFUSED — echo mismatch"
                    + (pending.length() == 0 ? " (armed clear)" : ""));
            Ops.setLastVerdict(context, "ha: COMMIT refused — echo mismatch");
            return;
        }
        String cur = Ops.addrFilter(context);
        Ops.setAddrFilter(context, pending);
        Ops.clearFilterPending(context);
        Log2.line(context, "ha: COMMIT_FILTER APPLIED old="
                + (cur.length() == 0 ? "(none)" : "'" + cur + "'") + " new="
                + (pending.length() == 0 ? "(none)" : "'" + pending + "'")
                + " (takes effect next pass; running passes snapshotted)");
        Ops.notifyKind(context, "ha", "KFD scope",
                pending.length() == 0
                        ? "deletion scope cleared — all numbers back in"
                                + " scope (next pass)"
                        : "deletion scope set: only numbers containing '"
                                + pending + "' are deleted (next pass)");
        Ops.setLastVerdict(context, "ha: scope "
                + (pending.length() == 0 ? "cleared" : "'" + pending + "'"));
    }

    private static void setKey(final Context context, final Intent intent) {
        String nk = strExtra(intent, "newkey");
        if (nk == null || nk.trim().length() == 0) {
            Log2.line(context, "ha: SET_KEY REFUSED — empty newkey (clearing via HA is not supported)");
            Ops.setLastVerdict(context, "ha: SET_KEY refused — empty");
            return;
        }
        nk = nk.trim();
        if (nk.length() < 8 || nk.length() > 64
                || nk.indexOf(',') >= 0 || nk.indexOf(':') >= 0
                || nk.matches(".*\\s.*")) {
            Log2.line(context, "ha: SET_KEY REFUSED — 8-64 chars, no comma/colon/whitespace"
                    + " (the companion's intent_extras delimiters)");
            Ops.setLastVerdict(context, "ha: SET_KEY refused — format");
            return;
        }
        Ops.setHaKey(context, nk);   // logs "HA key set" — value never logged
        Log2.line(context, "ha: SET_KEY rotated (len=" + nk.length() + ")");
        Ops.notifyKind(context, "ha", "KFD key", "HA key rotated via HA");
        Ops.setLastVerdict(context, "ha: key rotated");
    }

    /** RUN_PASS path (own goAsync lifecycle). */
    private void runPass(final Context context, final String source) {
        final PendingResult pr = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doPass(context, source);
                } catch (Throwable t) {
                    Log2.line(context, "RUN_PASS crashed: " + t);
                } finally {
                    pr.finish();
                }
            }
        }).start();
    }

    /** The shared provisioned pass: loud refusal when NOT provisioned
     *  for ANY type (never a silent provider no-op at the trigger
     *  layer), verdict to events.log + panel + notification. No role
     *  hand-back — nothing is ever taken. */
    private void doPass(final Context context, final String source) {
        if (!Ops.isProvisioned(context) && !Ops.isCallProvisioned(context)) {
            String v = "pass refused — NOT PROVISIONED; " + Ops.provisionStatus(context)
                    + " ; nothing deleted";
            Log2.line(context, "pass(" + source + "): " + v);
            Ops.setLastVerdict(context, source + ": " + v);
            Ops.notifyKind(context, "fail", "Retention pass refused — not provisioned", v);
            return;
        }
        String verdict = Ops.deletePass(context, source);
        Ops.setLastVerdict(context, source + ": " + verdict);
        // v1.11.0: broadcast/manual success is its own preference (default
        // ON — explicit triggers deserve feedback).
        Ops.notifyKind(context, "run_ok", "Retention pass complete (" + source + ")", verdict);
    }
}
