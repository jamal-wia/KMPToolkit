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

## Texts and language

The library has no text. `RingPresentationResolver` is asked when the alarm fires on Android, so the language the user
has by then applies, and when the alarm is scheduled on iOS.
