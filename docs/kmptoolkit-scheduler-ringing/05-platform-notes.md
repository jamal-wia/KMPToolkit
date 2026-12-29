# Platform notes

## Android

### Permissions

The library declares none. Your app declares:

| Permission | Without it |
|---|---|
| `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM` | The alarm is late; on 14+ only the fallback notification |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` | The fallback notification |
| `POST_NOTIFICATIONS` (requested at runtime, 13+) | Rings with no visible control for one minute; with the fallback, nothing |
| `USE_FULL_SCREEN_INTENT` | A heads-up notification instead of the full screen; still rings |
| `VIBRATE` | No vibration |
| `WAKE_LOCK` | The ring may start late or stall while the phone sleeps |

`AlarmRinging.readiness()` reports what is missing, a ringing or fallback channel the user blocked included.

### Components

The module declares a service of type `systemExempted`, a broadcast receiver for the notification buttons and the
activity of the built-in ringing screen, all `exported="false"`. The screen's theme is the style
`KMPToolkitRingingScreen`, which your app may [redefine](03-guide.md#android-the-built-in-ringing-screen).

### Google Play

Alarm, timer and calendar apps may declare `USE_EXACT_ALARM`; others use `SCHEDULE_EXACT_ALARM` and ask the user.
`USE_FULL_SCREEN_INTENT` needs a declaration in Play Console. Play also asks about foreground service types; follow what
your console shows for `systemExempted`.

### Limits

- A reboot or a force stop ends a ring and drops armed alarms and snoozes; the module stores nothing.
- A vendor's power manager may still interfere.
- Do Not Disturb settings that block alarms silence it.

## iOS

- AlarmKit needs iOS 26. The module links it weakly, so the app still runs on older versions, where alarm clocks fall
  back or fail.
- The app declares `NSAlarmKitUsageDescription`. The library declares nothing and shows no prompt from `schedule`.
- An alarm with a snooze or a countdown needs a [widget extension](03-guide.md#widget-extension-ios). The library sees
  that the app has a widget extension, not that it declares the alarm's Live Activity.
- AlarmKit overrides silent mode and Focus.
- Use one Kotlin framework for the module in an app: two frameworks that both contain it define the same Swift classes
  twice.
- A custom sound (`soundFileName`) may not repeat on some iOS versions; the default sound does.
- The system limits the number of alarms per app and publishes no number.
- A countdown before the alert and a snooze look alike to AlarmKit. A fixed date tells them apart. For a timer or a
  one-time time of day with a pre-alert it does not, so a replacement removes such a countdown, snoozed or not.
- Pausing the countdown before the alert makes the alert later than the fixed date says. Once that original time has
  passed, the paused alarm counts as snoozed: a replacement or `AlarmScheduler.cancel` leaves it, and it still rings.
  Call `AlarmRinging.cancel` first.
- When the system will not list the alarms, `cancel` removes every slot of the id, while `stop`, `snooze`, `pause` and
  `resume` do nothing and log, and the flows emit nothing.
- Button text is black on a light tint and white otherwise.
- Removing an alarm that the system refuses to remove is logged; the alarm may still alert.
