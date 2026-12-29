# Platform notes

## Android

### Permissions

The library declares none. Your app declares:

| Permission | Without it |
|---|---|
| `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM` | The alarm is late; on Android 12+ usually only the fallback notification |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` | The fallback notification |
| `POST_NOTIFICATIONS` (requested at runtime, 13+) | Rings with no visible control for one minute; with the fallback, nothing |
| `USE_FULL_SCREEN_INTENT` | A heads-up notification instead of the full screen; still rings |
| `VIBRATE` | No vibration |
| `WAKE_LOCK` | The ring may start late or stall while the phone sleeps |

`USE_EXACT_ALARM` exists from Android 13 (API 33): an app that declares it also declares `SCHEDULE_EXACT_ALARM` with
`android:maxSdkVersion="32"`. The block to copy is in [getting started](02-getting-started.md#android).

`AlarmRinging.readiness()` reports what is missing, a ringing or fallback channel the user blocked included.

### Components

The module declares a service of type `systemExempted`, a broadcast receiver for the notification buttons and the
activity of the built-in ringing screen, all `exported="false"`. The screen's theme is the style
`KMPToolkitRingingScreen`, which your app may [redefine](03-guide.md#android-the-built-in-ringing-screen).

### Google Play

- **Exact alarms.** Alarm, timer and calendar apps may declare `USE_EXACT_ALARM`. Others use `SCHEDULE_EXACT_ALARM`,
  which is denied by default on Android 14+ for most new installs: send the user to the setting
  (`AndroidPermission.ExactAlarm` of `kmptoolkit-permission`).
- **Full screen.** `USE_FULL_SCREEN_INTENT` needs a declaration in Play Console. Apps whose core function is alarms or
  calls get it by default after that. Any other app must send the user to the setting on Android 14+
  (`AndroidPermission.FullScreenNotifications`); until then the alarm rings with a heads-up notification. An app
  installed from the IDE does not show what Play will grant.
- **Foreground service type.** Play asks about foreground service types; follow what your console shows for
  `systemExempted`. The reason to give: the service continues an alarm the user set, started by an exact alarm.

### Limits

- A reboot or a force stop ends a ring and drops armed alarms and snoozes; the module stores nothing.
- A vendor's power manager may still interfere.
- Do Not Disturb settings that block alarms silence it.

## iOS

- Building an app with this module needs Xcode 27.0 or newer (and Kotlin 2.5.0 or newer), whether or not it ever
  rings; the app may still target iOS 15.
- A fallback notification is shown only if the app may post notifications.
- AlarmKit needs iOS 26. The module links it weakly, so the app still runs on older versions, where alarm clocks fall
  back or fail.
- The app declares `NSAlarmKitUsageDescription`. The library declares nothing and shows no prompt from `schedule`.
- An alarm with a snooze or a countdown needs a [widget extension](03-guide.md#widget-extension-ios). The library sees
  that the app has a widget extension, not that it declares the alarm's Live Activity. The app's `Info.plist` sets
  `NSSupportsLiveActivities` to `YES`.
- The library keeps no list of alarms and iOS gives no reboot signal: reconcile `IosAlarmRinging.alarms` with your own
  list when the app starts.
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
