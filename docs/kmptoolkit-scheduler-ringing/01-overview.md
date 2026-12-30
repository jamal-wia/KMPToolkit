# kmptoolkit-scheduler-ringing

Alarms that **ring until stopped**, with stop and snooze, on top of
[`kmptoolkit-scheduler`](../kmptoolkit-scheduler/01-overview.md). For apps that wake their user, not only remind them.

## Status

Android rings: a foreground service with sound, vibration and a notification with stop and snooze, a full-screen
ringing screen an app can restyle or replace with its own, and a fallback notification where the service may not run.

iOS rings through AlarmKit on iOS 26 and later. The module carries its own Swift code for that, so the app adds only the
dependency. On iOS the system draws the alarm and decides how long it sounds. See the [platform notes](05-platform-notes.md).

## How it fits with the scheduler

- The app schedules an alarm with `AlarmScheduler` and `AlarmDelivery.AlarmClock`; this module makes it ring.
- An alarm is addressed by the id it was scheduled under, also while it is snoozed.
- Every text comes from the app, through `RingPresentationResolver`.

## What this is not

- Not a scheduler: it keeps no list of alarms. After an Android reboot the app re-arms from its own.
- Not repeating alarms in the shared API: see [repeating alarms](03-guide.md#repeating-alarms), which arms the next
  occurrence on Android and repeats weekly through `IosAlarmRinging.schedule` on iOS.
- Not for plain reminders: `kmptoolkit-scheduler` alone is enough, and adds no components to your app.

## Testing

`kmptoolkit-scheduler-ringing-testing` has a fake `AlarmRinging`: see [testing](06-testing.md).
