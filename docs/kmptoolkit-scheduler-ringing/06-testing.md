# Testing

`kmptoolkit-scheduler-ringing-testing` ships `FakeAlarmRinging`, an in-memory `AlarmRinging`: your alarm screens and
logic run in a plain unit test, without a device.

```kotlin
commonTest.dependencies {
    implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
    implementation("io.github.jamal-wia:kmptoolkit-scheduler-ringing-testing")
}
```

## Ring, then act

Nothing rings by itself. The test says when an alarm fires, and the presentation is resolved then, as on Android. iOS
resolves it when the alarm is scheduled, so in a test of shared code do not rely on a change of language or settings
between scheduling and firing.

```kotlin
val ringing = FakeAlarmRinging(presentation = myPresentations, nowEpochMillis = { 0L })
ringing.fire(wakeUp)

viewModel.onSnoozeClick(wakeUp.id)

assertEquals(listOf(wakeUp.id), ringing.snoozeCalls)
assertTrue(wakeUp.id in ringing.snoozed)

ringing.fireSnooze(wakeUp.id) // it rings again
```

## Problems

| Script | What your code sees |
|---|---|
| `refuseSnooze = true` | `snooze` answers `false` and the alarm keeps ringing |
| `problems = setOf(RingingProblem.NotificationsOff)` | `readiness()` answers it; alarms still ring |
| A presentation without `snooze` | `snooze` answers `false` |

A scheduler scripted to fail does not refuse a snooze; set `refuseSnooze` as well.

## Ended without your code

The user can end a ring on the notification, on the ringing screen or, on iOS, on the system's screen, and an Android ring can reach its limit.
Your code only sees `isRinging` turn `false`. To test that, call `stop` or `snooze` from the test and then
`clearRecordings()`.

## The armed alarm

Pass the scheduler your code arms alarms with, and `cancel` removes the alarm from it, as the real ringing does:

```kotlin
val scheduler = RecordingAlarmScheduler() // from kmptoolkit-scheduler-testing
val ringing = FakeAlarmRinging(presentation = myPresentations, scheduler = scheduler)
```

- A fired alarm stays in `armed`, although a real one is gone once it has fired. Assert that your code armed the next
  occurrence through `scheduleCalls` or the new fire time.
- Assert on `armed`, not `cancelledIds`: the real ringing also cancels a snooze id of its own, through `cancelAll`.
- If the scheduler's `cancel` throws, the ring ends and a pending snooze stays.

## API

| Member | Contract |
|---|---|
| `FakeAlarmRinging(presentation, scheduler = null, nowEpochMillis = { 0 })` | `nowEpochMillis` is where a snooze counts from; no real clock is read. |
| `fire(alarm)` | Rings it. An id that rings stays one ring, in its place; its pending snooze stays. A `cancel` while the resolver runs wins. |
| `fireSnooze(id)` | Rings the pending snooze of `id`; `false` if there is none or it was cancelled meanwhile. |
| `ringing` | `FakeRing(alarm, presentation)` of everything ringing, oldest first. |
| `snoozed` | Pending snoozes by the app id; `fireAtEpochMillis` is when each rings. |
| `stopCalls`, `snoozeCalls`, `cancelCalls` | The ids asked for, whatever the outcome. |
| `refuseSnooze`, `problems` | The scripts above. |
| `clearRecordings()` | Drops the recorded calls only. |

## What it does not do

It implements `AlarmRinging` only. Code that uses `AndroidAlarmRinging.ringing` or `IosAlarmRinging` needs a small fake
of your own, which opts in to `ToolkitInheritanceApi`; better, have such code ask for the narrow thing it uses.

It makes no sound, shows nothing, has no time limit of a ring and ignores platform options. A snooze is kept in
`snoozed`; it is not armed on the scheduler. The fake may be used from several coroutines; the scheduler and resolver you
pass must be safe for that themselves (`RecordingAlarmScheduler` is not thread-safe).
