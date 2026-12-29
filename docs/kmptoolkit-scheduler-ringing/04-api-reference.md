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

## iOS

Everything below is in `iosMain`.

### createAlarmRinging

```kotlin
public fun createAlarmRinging(
    scheduler: () -> AlarmScheduler,
    presentation: RingPresentationResolver,
): IosAlarmRinging
```

`scheduler` is the one that was given `engine`; it is asked for lazily and used by `cancel` only.

### IosAlarmRinging

```kotlin
public interface IosAlarmRinging : AlarmRinging {
    public val engine: AlarmClockEngine
    public val authorization: Flow<AlarmKitAuthorization>
    public suspend fun requestAuthorization(): AlarmKitAuthorization
    public suspend fun schedule(alarm: AlarmKitAlarm): AlarmClockUnavailable?
    public suspend fun pause(id: String)
    public suspend fun resume(id: String)
    public val alarms: Flow<List<AlarmKitAlarmState>>
}
```

| Member | Contract |
|---|---|
| `engine` | Arms a fixed-date alarm with the presentation resolved at schedule time. Never prompts. |
| `requestAuthorization` | The only call that prompts. Without the usage description, before iOS 26 or once answered it returns the state. |
| `schedule` | Arms or replaces by id, the scheduler's pending notification included; `null` on success. Throws `IllegalArgumentException` for an intent that is not a `LiveActivityIntent`. |
| `stop` | Silences an alerting alarm of the id. A snooze stays. |
| `snooze` | `true` if an alerting alarm with a snooze was put into its countdown. |
| `cancel` | Calls `AlarmScheduler.cancel` and removes every alarm of the id in every state, listed or not. |
| `pause`, `resume` | Act on a counting or paused alarm; otherwise nothing. |
| `alarms` | The app's alarms by UUID and state, now and at every change. |
| `readiness` | `UnsupportedOsVersion` alone before iOS 26; else any of `UsageDescription`, `AlarmAuthorization`, `WidgetExtension`. |

### Types

| Type | Contents |
|---|---|
| `AlarmKitAuthorization` | `Unsupported`, `NotDetermined`, `Denied`, `Authorized` |
| `AlarmKitAlarm` | `id`, `schedule` (`null` for a timer), `presentation`, `metadata` |
| `AlarmKitSchedule` | `Fixed(epochMillis)`, `Daytime(hour, minute, weekdays)` |
| `AlarmKitWeekday` | `Monday` .. `Sunday` |
| `AlarmKitOptions` | `localizedTitle`, `countdown`, `customButton`, `stopIntent`; a `RingPlatformOptions` |
| `AlarmKitLocalizedText` | `key`, `table` |
| `AlarmKitCountdown` | `title`, `preAlert`, `pause` |
| `AlarmKitPause` | `pauseLabel`, `pausedTitle`, `resumeLabel` |
| `AlarmKitCustomButton` | `label`, `systemImageName`, `intent`; replaces the snooze button, the snooze duration stays |
| `AlarmKitAlarmState` | `uuid`, `state` (`Scheduled`, `Countdown`, `Paused`, `Alerting`) |

### alarmKitIdentifier

```kotlin
public const val ALARM_KIT_SLOTS: Int = 4
public fun alarmKitIdentifier(id: String, slot: Int = 0): String
```

The upper-case UUID behind an id in one slot, for the app's own intents and widget. An id has four slots because a
replacement is armed beside the old alarm, and alerting and snoozed alarms keep theirs. With all four held by alarms that
have alerted, scheduling answers `PlatformError` and changes nothing.
