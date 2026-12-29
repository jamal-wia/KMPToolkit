# Platform notes

## Android

### Permissions

The library declares none. Your app declares:

| Permission | Without it |
|---|---|
| `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM` | The alarm is late; on 14+ only the fallback notification |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` | The fallback notification |
| `POST_NOTIFICATIONS` (requested at runtime, 13+) | Rings with no visible control for one minute; with the fallback, nothing |
| `USE_FULL_SCREEN_INTENT` | A heads-up notification instead of your screen; still rings |
| `VIBRATE` | No vibration |
| `WAKE_LOCK` | The ring may start late or stall while the phone sleeps |

`AlarmRinging.readiness()` reports what is missing, a ringing or fallback channel the user blocked included.

### Components

The module declares a service of type `systemExempted` and a broadcast receiver for the notification buttons, both
`exported="false"`.

### Google Play

Alarm, timer and calendar apps may declare `USE_EXACT_ALARM`; others use `SCHEDULE_EXACT_ALARM` and ask the user.
`USE_FULL_SCREEN_INTENT` needs a declaration in Play Console. Play also asks about foreground service types; follow what
your console shows for `systemExempted`.

### Limits

- A reboot or a force stop ends a ring and drops armed alarms and snoozes; the module stores nothing.
- A vendor's power manager may still interfere.
- Do Not Disturb settings that block alarms silence it.

## iOS

Nothing rings yet; see the [overview](01-overview.md#status).
