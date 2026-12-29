# Testing

`kmptoolkit-scheduler-ringing-testing` ships `FakeAlarmRinging`, an in-memory `AlarmRinging`: your alarm screens and
logic run in a plain unit test, without a device.

```kotlin
dependencies {
    implementation("io.github.jamal-wia:kmptoolkit-scheduler-ringing")
    testImplementation("io.github.jamal-wia:kmptoolkit-scheduler-ringing-testing")
}
```

## Ring, then act

Nothing rings by itself. The test says when an alarm fires:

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

## The armed alarm

Pass the scheduler your code arms alarms with, and `cancel` removes the alarm from it, as the real ringing does:

```kotlin
val scheduler = RecordingAlarmScheduler() // from kmptoolkit-scheduler-testing
val ringing = FakeAlarmRinging(presentation = myPresentations, scheduler = scheduler)
```

## API

| Member | Contract |
|---|---|
| `FakeAlarmRinging(presentation, scheduler = null, nowEpochMillis = { 0 })` | `nowEpochMillis` is where a snooze counts from; no real clock is read. |
| `fire(alarm)` | Rings it. An id that rings stays one ring, in its place; its pending snooze stays. |
| `fireSnooze(id)` | Rings the pending snooze of `id`; `false` if there is none. |
| `ringing` | `FakeRing(alarm, presentation)` of everything ringing, oldest first. |
| `snoozed` | Pending snoozes by the app id; `fireAtEpochMillis` is when each rings. |
| `stopCalls`, `snoozeCalls`, `cancelCalls` | The ids asked for, whatever the outcome. |
| `refuseSnooze`, `problems` | The scripts above. |
| `clearRecordings()` | Drops the recorded calls only. |

## What it does not do

It makes no sound, shows nothing, has no time limit of a ring and ignores platform options. A snooze is kept in
`snoozed`; it is not armed on the scheduler.
