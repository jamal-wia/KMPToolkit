# kmptoolkit-scheduler-ringing

Alarms that **ring until stopped**, with stop and snooze, on top of
[`kmptoolkit-scheduler`](../kmptoolkit-scheduler/01-overview.md). For apps that wake their user, not only remind them.

## Status

The module holds the shared types: the `AlarmRinging` contract, the presentation of an alarm and the problems a device
can report. It has no factory yet, so nothing rings through it: the Android ringing and the iOS (AlarmKit) ringing are
built on these types. Until then, the scheduler's guide has a
[ringing recipe](../kmptoolkit-scheduler/03-guide.md#ringing-android) for Android.

## How it fits with the scheduler

- The app schedules an alarm with `AlarmScheduler` and `AlarmDelivery.AlarmClock`; this module makes it ring.
- An alarm is addressed by the id it was scheduled under, also while it is snoozed.
- Every text comes from the app, through `RingPresentationResolver`.

## What this is not

- Not a scheduler: it keeps no list of alarms, and after a reboot the app re-arms from its own.
- Not repeating alarms: the app arms the next occurrence.
- Not for plain reminders: `kmptoolkit-scheduler` alone is enough, and adds no components to your app.

## Testing

`kmptoolkit-scheduler-ringing-testing` has a fake `AlarmRinging`: see [testing](06-testing.md).
