# Home Assistant management commands

Keep For Days (v1.1.0+) can be fully managed from Home Assistant over
the companion app's `command_broadcast_intent` transport — no network
permission, no root; the app stays fully offline. One shared key gates
every command; the key is set in the app (sidebar → Basic → Home
Assistant key) and possession of it is full control of the deletion
policy for that device — keep it secret.

## Setup

1. Set the shared key in the app (sidebar → Basic → Home Assistant
   key). The first key can only be set app-side; later rotations can
   come from HA (`SET_KEY`).
2. In HA, find your device's notification service: Developer Tools →
   Actions, search `notify.mobile_app_`. (Current HA has no legacy
   `notify.<name>` services — a bare `notify.<name>` call fails with
   "Action not found".)
3. Optional, for state feedback: enable the companion app's **Last
   Notification** sensor (Companion App → Settings → Manage Sensors)
   and add `com.messages.keepfordays` to its allow list, so the sensor
   only captures this app's notifications.

## Transport

Every command is one notification. The companion turns
`command_broadcast_intent` into an explicit broadcast to the app's
manifest receiver — `intent_package_name` is **REQUIRED** (dropping it
silently fails delivery):

```yaml
- action: notify.mobile_app_<name>
  data:
    message: command_broadcast_intent
    data:
      intent_package_name: com.messages.keepfordays
      intent_action: com.messages.keepfordays.action.<ACTION>
      intent_extras: "key:<YOUR_SHARED_KEY>[,<name>:<value>…]"
```

`intent_extras` is comma-separated `name:value` pairs. The canonical
form has no spaces (`key:K,h:5,m:30`); spaces after commas are
tolerated — the app matches names ignoring surrounding whitespace —
because some companion versions mangle spaced pair names.

The companion types bare numeric values as Integer extras and
`true`/`false` as Boolean; the app accepts both typed and string
forms, so `h:5` and `h:"5"` behave identically.

## Commands

All actions are prefixed `com.messages.keepfordays.action.`:

| Action | Extras | Behavior |
|---|---|---|
| `RUN_RETENTION` | `key` | Runs the retention pass now (per-type provisioned gate). |
| `REPORT` | `key`, optional `seq` | Posts the machine-parseable state notification (see below). |
| `SET_SCHEDULE` | `key`, `on` (`true`/`false`), optional `seq` | Toggles the daily schedule (existing prereq gates apply). |
| `SET_RUN_TIME` | `key`, `h` (0-23), `m` (0-59), optional `seq` | Sets the daily run time; re-arms the schedule if it is ON. |
| `SET_WINDOW` | `key`, `days` (1-36500), optional `seq` | `days ≥ current`: applies immediately. `days < current`: ARMS only (nothing changes; 10-minute expiry). |
| `COMMIT_WINDOW` | `key`, optional `days` echo, optional `seq` | Applies the armed pending reduction; refuses if missing, expired, or echo-mismatched. |
| `SET_FILTER` | `key`, `val` (≤32 chars, no `,`/`:`; other non-digits are stripped for matching; ≥1 digit required; absent/empty = clear), optional `seq` | Sets/clears the deletion scope: only numbers containing `val` are deleted. No scope → scope: applies immediately (pure narrowing). Scope → different scope or clear: ARMS only (widening un-protects rows; 10-minute expiry). |
| `COMMIT_FILTER` | `key`, optional `val` echo, optional `seq` | Applies the armed scope change; refuses if missing, expired, or echo-mismatched. |
| `SET_KEY` | `key`, `newkey` (8-64 chars, no `,`/`:`/whitespace), optional `seq` | Rotates the shared key. Bootstrap (first key) is app-side only. |

**Reducing the retention window is always the two-step** — `SET_WINDOW`
with a smaller `days` arms it (the app posts an ARMED notice and changes
nothing; the pending value expires after 10 minutes), then
`COMMIT_WINDOW` applies it. An optional `days` echo on the commit must
match the armed value. Increases apply immediately. The deletion scope
follows the same doctrine in reverse: setting a scope where none
existed is pure narrowing and applies immediately; **clearing or
switching a scope is always the two-step** (`SET_FILTER` arms,
`COMMIT_FILTER` applies) — a scope change can un-protect rows the old
scope sheltered. Config changes take
effect at the next pass; a running pass works from its start-time
snapshot.

**Replay guard:** any command may carry `seq:<n>`; a value ≤ the last
applied seq is dropped (FCM can reorder/repeat).

**Refusal behavior:** wrong or missing key, invalid parameters, and
unprovisioned passes are refused **loudly to the app's event log but
silently everywhere else** — no notification, nothing runs, and key
values are never logged. A hostile local app cannot spam the
notification shade with forged broadcasts.

## Examples

Run the pass now:

```yaml
intent_action: com.messages.keepfordays.action.RUN_RETENTION
intent_extras: "key:<YOUR_SHARED_KEY>"
```

Set the daily run time to 05:30:

```yaml
intent_action: com.messages.keepfordays.action.SET_RUN_TIME
intent_extras: "key:<YOUR_SHARED_KEY>,h:5,m:30"
```

Reduce the window to 14 days (two steps):

```yaml
# step 1 — arm (nothing changes yet)
intent_action: com.messages.keepfordays.action.SET_WINDOW
intent_extras: "key:<YOUR_SHARED_KEY>,days:14"
# step 2 — commit within 10 minutes
intent_action: com.messages.keepfordays.action.COMMIT_WINDOW
intent_extras: "key:<YOUR_SHARED_KEY>,days:14"
```

Scope deletions to numbers containing `0199` (applies immediately when
no scope was set; clearing later is the two-step). Matching strips
non-digit characters from both sides — a full 10-digit value works
against every stored format:

```yaml
intent_action: com.messages.keepfordays.action.SET_FILTER
intent_extras: "key:<YOUR_SHARED_KEY>,val:(512) 555-0199"
# later, to clear or switch (two steps):
intent_action: com.messages.keepfordays.action.SET_FILTER
intent_extras: "key:<YOUR_SHARED_KEY>"        # arm the clear
intent_action: com.messages.keepfordays.action.COMMIT_FILTER
intent_extras: "key:<YOUR_SHARED_KEY>"
```

Rotate the shared key (8-64 chars; `,` `:` and whitespace are
unsendable through the transport and refused at set-time):

```yaml
intent_action: com.messages.keepfordays.action.SET_KEY
intent_extras: "key:<OLD_KEY>,newkey:<NEW_KEY>"
```

## State feedback

`REPORT` posts a single notification line starting with `kfd_state`,
`k=v` space-separated (quoted strings):

```
kfd_state ver=1.1.0 window=30d filter=none schedule=ON run=11:30 next=2026-12-05 11:30 provisioned=sms+calls verdict="ha: pass complete — nothing older than 30d" today=0/4/2 ops=run_retention,report,set_window,commit_window,set_filter,commit_filter,set_schedule,set_run_time,set_key
```

- `provisioned=` ∈ {`none`, `sms`, `calls`, `sms+calls`}
- `filter=` ∈ {`none`, the scope value} — v1.2.0+; the active deletion
  scope (only numbers containing the value are deleted)
- `next=-` when the schedule is OFF
- `verdict` is the last pass/command result (it is carried on every
  REPORT, so it may read as stale after time — it is not a fresh event)
- `today=` is v1.1.2+ — SMS/MMS/calls deleted since local midnight,
  counted app-side, so a REPORT returns the true day-count at any time

The HA companion's **Last Notification** sensor surfaces this line as
its state (`sensor.<device>_last_notification`), which makes the app's
state queryable in HA like any entity.

## Troubleshooting

- **Nothing happens at all** — check `intent_package_name` is present
  (without it the broadcast is implicit and never reaches the
  receiver), then the key (Logs in the app show `ha: REFUSED — key
  mismatch` or `ha: refused — no key configured`).
- **Commands stopped working, other notifications still arrive** — a
  force-stopped app is deaf to broadcasts (Android's stopped state
  suspends manifest receivers; no refusal is logged). Launch the app
  once to clear it.
- **Replies seem slow** — they're instant while the device is in use;
  doze can defer them by minutes. Commands still apply during the
  delay.
- **No replies visible in HA** — enable the Last Notification sensor
  and allowlist `com.messages.keepfordays` (Setup step 3).
