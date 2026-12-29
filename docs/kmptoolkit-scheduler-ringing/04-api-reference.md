# API reference

Package `io.github.jamal_wia.kmptoolkit.scheduler.ringing`. All of it is common code.

## AlarmRinging

```kotlin
public interface AlarmRinging {
    public suspend fun stop(id: String)
    public suspend fun snooze(id: String): Boolean
    public suspend fun cancel(id: String)
    public fun isRinging(id: String): Flow<Boolean>
    public suspend fun readiness(): Set<RingingProblem>
}
```

| Member | Contract |
|---|---|
| `stop` | Ends the ringing. A no-op if `id` is not ringing. A pending snooze stays armed. |
| `snooze` | Arms `id` to ring again after its snooze duration and ends the ring. `false` if it is not ringing, offers no snooze or the snooze could not be armed (a throwing scheduler included); then it keeps ringing. |
| `cancel` | Removes the armed alarm, a pending snooze and the ringing of `id`. |
| `isRinging` | Whether `id` rings now. On iOS known only while the app's process runs. |
| `readiness` | What is missing for a full ring on this device; empty when nothing is. |

## RingPresentationResolver

```kotlin
public fun interface RingPresentationResolver {
    public fun presentationFor(alarm: ScheduledAlarm): RingPresentation
}
```

`alarm.id` is the app's own id, also for a snoozed ring, whose `fireAtEpochMillis` is the time of the snooze. Android
asks when the alarm fires, iOS when it is scheduled. It may be called on any thread; the alarm waits for it, so it must
return quickly, and it must not throw: an alarm that cannot be presented may not ring.

## RingPresentation

| Property | Default | Meaning |
|---|---|---|
| `title: String` | | The alarm's title. |
| `stopLabel: String` | | Stop button. iOS uses it on 26.0 only. |
| `body: String?` | `null` | Second line. Android only. |
| `snooze: RingSnooze?` | `null` | Snooze button and duration; `null` offers none. |
| `tintArgb: Int?` | `null` | Accent colour, `0xAARRGGBB`. |
| `soundFileName: String?` | `null` | iOS bundled sound file. |
| `platform: RingPlatformOptions?` | `null` | Options of one platform; the other ignores them. |

## RingSnooze

`RingSnooze(label: String, duration: Duration)`. The duration must be positive and finite, else
`IllegalArgumentException`.

## RingPlatformOptions

A marker for the options of one platform. Its implementations are types of this module.

## RingingProblem

The values describe the device and the app's setup, not one alarm. `WidgetExtension` matters only to alarms with a snooze
or a countdown, `VibratePermission` to alarms that vibrate, `FullScreenIntent` to alarms that take the whole screen.

| Value | Platform |
|---|---|
| `ExactAlarmAccess`, `NotificationsOff`, `FullScreenIntent`, `ForegroundServicePermission`, `VibratePermission`, `WakeLockPermission` | Android |
| `UnsupportedOsVersion`, `UsageDescription`, `AlarmAuthorization`, `WidgetExtension` | iOS |
