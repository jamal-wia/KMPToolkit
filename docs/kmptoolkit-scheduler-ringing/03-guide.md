# Guide

## Stop, snooze, cancel

| Call | The current ring | A pending snooze | The armed alarm |
|---|---|---|---|
| `AlarmRinging.stop(id)` | ends | stays | stays |
| `AlarmRinging.snooze(id)` | ends, once the snooze is armed | armed | stays |
| `AlarmRinging.cancel(id)` | ends | removed | removed |
| `AlarmScheduler.cancel(id)` | stays | stays | removed |

Use `AlarmRinging.cancel` when the user deletes an alarm, and before you replace one that may be snoozed.

`snooze` returns `false` when the alarm does not ring, offers no snooze, or the snooze could not be armed. In the last
case it keeps ringing: tell the user, do not treat it as snoozed.

## A snooze and the next occurrence

A snooze is armed apart from the alarm, so arming tomorrow's occurrence under the same id when today's fires does not
overwrite it.

It is armed under `<id>#snooze` on Android, with the alarm's id in its payload under the reserved key
`kmptoolkit_ringing_snooze_of`. So:

- do not use `<another alarm's id>#snooze` as an id of your own: that alarm's snooze would replace it, and its `cancel`
  would remove it;
- do not use `kmptoolkit_ringing_snooze_of` as a payload key;
- an `AlarmShowIntentResolver` sees the snooze as it is armed, with the suffixed id and the reserved key, not the
  alarm's id.

After a reboot a pending snooze is gone, like every armed alarm. To restore it, the app has to schedule the snooze as it
was armed, id and payload included; arming it under the alarm's id would replace the next occurrence.

## Android: how an alarm rings

The handler checks what the app may do and starts the ring service. The newest alarm makes the sound and the vibration;
every ringing alarm has its own notification with its buttons, and ending one passes the sound to the next. A silent
alarm mutes nothing. The same id firing twice is one ring.

`AndroidRingOptions`, passed as `RingPresentation.platform`, chooses the sound, a fade-in, the vibration, the screen and
a limit. The sound is alarm audio at the user's alarm volume, which the library never changes; during a call it is
quieter. A sound that cannot be played, or is not ready within five seconds, gives way to the system alarm, the ringtone
and then a generated tone.

A ring goes on until it is stopped, snoozed, cancelled or its limit passes. A swiped-away notification is posted again.
If Android kills the process, the ring comes back with it, its limit starting again, and `Started` is told once more.
A reboot ends it.

## Android: when the service may not run

Without the foreground-service permissions, without exact-alarm access on Android 14 and later, or when the system
refuses the start, a notification on the fallback channel rings instead: the system plays the alarm sound and repeats
it until the user answers or opens the notification shade. Stop and snooze work, and the listener gets `Degraded` with
`onlyNotification = true`. On Android 8 and later the system takes such a notification away when a `Stop` limit passes;
a limit that snoozes works only while the process runs. With notifications, or the fallback channel, off as well nothing
can be shown or played: the alarm does not ring, and `Stopped` with `NothingToShow` follows `Degraded`.

With notifications off and the service able to run, it rings for one minute at most: nobody could stop it.

## Android: your own ringing screen

```kotlin
val screen: PendingIntent = PendingIntent.getActivity(
    context, 0, Intent(context, RingingActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
)
presentation.copy(platform = AndroidRingOptions(screen = RingScreen.Custom(screen)))
```

The activity draws `ringing.ringing` and answers with `ringing.stop(id)` and `ringing.snooze(id)`; it sets
`showWhenLocked` and `turnScreenOn` itself. Close it when the list is empty. Leaving it does not stop the alarm. Android
shows it over the lock screen or an idle device; while the device is in use it shows a heads-up notification instead.

## Android: the system's "next alarm"

A snooze reaches the scheduler under its own id, so give a show-intent resolver the alarm as you know it:

```kotlin
AlarmShowIntentResolver { armed -> editAlarmIntent(ringing.originalOf(armed).id) }
```

## Android: after a reboot

Re-arm the alarms from your own list. For a pending snooze, keep `AlarmRingingEvent.Snoozed.snooze` when you are told of
it, and schedule it again as it is while `untilEpochMillis` is still ahead. Drop it once you are told `Started`,
`Stopped` or cancel the id.

## Texts and language

The library has no text. `RingPresentationResolver` is asked when the alarm fires on Android, so the language the user
has by then applies, and when the alarm is scheduled on iOS.
