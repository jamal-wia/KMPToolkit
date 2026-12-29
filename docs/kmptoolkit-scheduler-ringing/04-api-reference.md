# API reference

Package `io.github.jamal_wia.kmptoolkit.scheduler.ringing`. The [Android](#android) types are in `androidMain`, the rest is common code.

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

## Android

### createAlarmRinging

```kotlin
public fun createAlarmRinging(
    context: Context,
    scheduler: () -> AlarmScheduler,
    config: AndroidAlarmRingingConfig,
    presentation: RingPresentationResolver,
    listener: AlarmRingingListener = AlarmRingingListener {},
): AndroidAlarmRinging
```

Call it in `Application.onCreate`; the latest instance serves the system's components. `scheduler` is asked at use time
and its calls must return promptly: a snooze in flight holds back `stop`. A throwing `presentation` gives a ring with
the alarm's own notification title and body and no buttons, stopped by touching or dismissing its notification; a blank
`stopLabel` does the same. Members of the result are safe to call from any thread.

### AndroidAlarmRinging

| Member | Contract |
|---|---|
| `handler(type)` | The `AlarmHandler` that makes a fired alarm of `type` ring. It never throws. |
| `ringing: StateFlow<List<RingingAlarm>>` | The alarms ringing now, oldest first. |
| `originalOf(alarm)` | A snooze with the alarm's own id and without the reserved payload key; any other alarm unchanged. |

`RingingAlarm(alarm, presentation)` has `id`.

### AndroidAlarmRingingConfig and RingChannel

| Property | Meaning |
|---|---|
| `channel: RingChannel` | Channel of a ringing alarm; silent. |
| `fallbackChannel: RingChannel` | Channel with the alarm sound, used without the service. Another id than `channel`'s. |
| `notificationId: Int` | Not 0. Used without a tag for the newest alarm, with the alarm's id as tag for the others. |
| `smallIcon: Int` | Drawable resource. |
| `snoozeIdSuffix: String` | `#snooze` by default. `<another id> + suffix` is reserved; keep it across app versions. |

`RingChannel(id, name)`: neither blank.

### AndroidRingOptions

| Property | Default | Meaning |
|---|---|---|
| `sound: RingSound` | `SystemAlarm` | `SystemAlarm`, `FromUri(uri)` or `Silent`. |
| `fadeIn: Duration` | zero | Time to full volume. |
| `vibration: RingVibration` | `Default` | `Default`, `Pattern(timingsMillis)` (off, on, off, on...) or `None`. |
| `screen: RingScreen` | `BuiltIn` | `BuiltIn` (no screen yet), `Custom(pendingIntent)` or `None`. |
| `limit: RingLimit?` | `null` | `RingLimit(after, action)`, `action` being `Stop` or `Snooze`. |

A negative or infinite `fadeIn`, a limit that is not positive and finite, and a pattern that never vibrates throw
`IllegalArgumentException`.

### AlarmRingingListener

`suspend fun onEvent(event: AlarmRingingEvent)`, one event at a time on a background thread; what it throws is logged.
Delivery is best effort: the
broadcast of an alarm or a button waits for it five seconds at most. Every event has `id`, the app's own.

| Event | When |
|---|---|
| `Started(ringing)` | An alarm began to ring, or was resumed after its process died. |
| `Stopped(id, by)` | It ended without a snooze: `Request`, `Cancel`, `Button`, `Limit` or `NothingToShow`. |
| `Snoozed(id, snooze, untilEpochMillis, result)` | A snooze was armed; `snooze` scheduled again restores it. |
| `SnoozeRefused(id, result)` | No snooze could be armed; it keeps ringing. Repeats with each period of a snoozing limit. |
| `Degraded(id, problems, onlyNotification)` | It does not ring in full; `onlyNotification` for the fallback. |
