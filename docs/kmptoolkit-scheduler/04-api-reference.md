# kmptoolkit-scheduler — API reference

Every public symbol in `io.github.jamal_wia.kmptoolkit.scheduler`, and the contract it holds to.

## Factories

The two platforms need different inputs, so there is no common factory — construct the scheduler in
platform code and pass the `AlarmScheduler` interface around.

### `createAlarmScheduler` (Android)

```kotlin
public fun createAlarmScheduler(
    context: Context,
    handlers: List<AlarmHandler> = emptyList(),
    config: AlarmSchedulerConfig = AlarmSchedulerConfig(),
    showIntentResolver: AlarmShowIntentResolver = /* the launcher activity */,
): AlarmScheduler
```

Creates the `AlarmManager`-backed scheduler **and registers `handlers`** for fired alarms.
Registration is process-scoped: a `BroadcastReceiver` is instantiated by the framework and cannot
be given dependencies any other way.

- **Call it from `Application.onCreate`.** An alarm may fire in a process created for that alarm.
- Only `context.applicationContext` is retained, so passing an `Activity` leaks nothing.
- Calling it twice **replaces** the previous registration; the earlier handler list stops receiving
  alarms. Pass every handler to one call.

```kotlin
public fun createAlarmScheduler(
    context: Context,
    handlerProvider: () -> Collection<AlarmHandler>,
    config: AlarmSchedulerConfig = AlarmSchedulerConfig(),
    showIntentResolver: AlarmShowIntentResolver = /* the launcher activity */,
): AlarmScheduler
```

*Since 1.5.0.* The same scheduler, with handlers looked up **at fire time**: `handlerProvider` is
called on a background thread for every fired alarm and never during this call. For handlers that
depend on the scheduler themselves, which the list overload turns into a construction cycle.

- Same process-scoped registration, same `Application.onCreate` rule, same last-call-wins rule.
- The provider must be cheap to call repeatedly and must not throw; an exception from it drops that
  alarm.

### `AlarmShowIntentResolver` (Android)

```kotlin
public fun interface AlarmShowIntentResolver {
    public fun showIntentFor(alarm: ScheduledAlarm): PendingIntent?
}
```

What opens when the user taps the system's "next alarm" for an `AlarmDelivery.AlarmClock` alarm; `null` for nothing.
Called once per such `schedule`, on the calling coroutine, before the scheduler's lock, and not for `Standard` alarms.
An exception from it propagates out of `schedule` with nothing armed or changed. The default opens the app's launcher
activity with an immutable `PendingIntent`, and gives `null` when there is none. The scheduler holds the resolver, so
it must not capture UI objects.

### `createAlarmScheduler` (iOS)

```kotlin
public fun createAlarmScheduler(
    soundResolver: AlarmSoundResolver = AlarmSoundResolver { null },
    config: AlarmSchedulerConfig = AlarmSchedulerConfig(),
    alarmClockEngine: AlarmClockEngine? = null,
): AlarmScheduler
```

Creates the `UNUserNotificationCenter`-backed scheduler. No handlers: iOS runs none of your code at
fire time. It never requests notification authorization — that stays your app's call. `alarmClockEngine` arms
`AlarmDelivery.AlarmClock` alarms; without one they are `NotConfigured`.

### `AlarmClockEngine` (iOS)

```kotlin
public interface AlarmClockEngine {
    public suspend fun schedule(alarm: ScheduledAlarm): AlarmClockUnavailable?
    public suspend fun cancel(ids: List<String>)
}
```

| Member | Contract of an implementation |
|---|---|
| `schedule` | Arms `alarm`, replacing what the engine holds under `alarm.id`; returns `null` on success, otherwise why nothing was armed. A call that returns a reason or throws, cancellation included, leaves the new alarm unarmed and should leave an earlier one as it was. Never prompts and never throws for a platform refusal. |
| `cancel` | Removes the not yet fired alarms with these ids, ignoring ids it holds none for. Never throws for a platform refusal; an exception thrown all the same is logged and ignored by the scheduler. |

Both are called while the scheduler holds its process-wide lock: they never overlap, and they must not call back into an
`AlarmScheduler`. They must finish promptly, without waiting for the user or for a lock of the app's own: while one runs,
every other `schedule` and `cancel` waits, and the removal cannot be cancelled.

`cancel`, and a replacement by `schedule`, remove only what has not fired yet. An alarm that is alerting, or was snoozed
and waits to alert again, has fired and is left as it is.

What the scheduler does around it:

- An alarm clock the engine accepts answers `AlarmClock`, and the pending notification of the id is removed. The
  notification permission and the 64-request cap are not consulted.
- A refusal with `AlarmClockFallback.Fail` answers `Failed(AlarmClockNotAvailable(reason))` and changes nothing.
- A refusal with `AlarmClockFallback.Standard` arms the notification, then removes the engine's alarm of the id and
  answers `FellBack(reason, Exact)`. If the notification cannot be armed, the answer is its `Failed` and the engine's
  earlier alarm stays.
- A `Standard` alarm that was armed removes the engine's alarm of the id.
- `cancel` and `cancelAll` clear both kinds.
- A cancellation that lands after the new alarm was armed, while the other kind is being removed, does not undo it: the
  id is not left armed twice by it.
- If the engine fails to remove its alarm (it throws, or swallows a refusal), the call still reports what it armed. The
  old alarm may then fire once more; the next `schedule` or `cancel` of the id asks the engine again.

## `AlarmScheduler`

```kotlin
public interface AlarmScheduler {
    public suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult
    public suspend fun cancel(id: String)
    public suspend fun cancelAll(ids: Collection<String>)
}
```

Stateless: it remembers nothing, persists nothing, and cannot enumerate armed alarms.
Implementations are safe to call from any thread, and concurrent calls for one id apply whole, one
after the other — on Android every `schedule` and `cancel` in the process is serialized, across every
scheduler instance, so two overlapping schedules of one id never arm one call's time with the other's
content.

| Member | Contract |
|---|---|
| `schedule` | Arms `alarm`, replacing any pending alarm with the same `id`. A fire time in the past is legal — Android fires it immediately, iOS clamps the trigger to one second out. On Android, if the platform refuses to cancel the replaced alarm, or the process dies after the new alarm was armed and before the old one was retired, that alarm stays armed and may still fire once more; the call still reports the new alarm, and the next successful `schedule` or a `cancel` of the id retires it. After three such refusals or deaths in a row for one id (no successful `schedule` or `cancel` in between), `schedule` answers `Failed` until `cancel(id)` — see the `Failed` row. Never throws for a permission or platform refusal; those come back in the result — including Android's cap of 500 concurrent alarms per app, reported as `Failed(PlatformError)`. A system service that cannot be reached on Android (the lookup answers null, or throws because the system server is restarting) is a refusal too: `Failed(SchedulerUnavailable)`, nothing armed. On iOS every refusal arrives from `UNUserNotificationCenter` as a value (authorization status, pending list, the add's `NSError`) and is mapped to a result. An exception that is not a refusal - one thrown by your `AlarmSoundResolver`, `AlarmShowIntentResolver` or `AlarmClockEngine.schedule`, or a cancellation - propagates instead; nothing new is armed and the scheduler stays usable (except that on iOS a cancellation that lands after the new alarm was armed, while an alarm of the other kind is being removed, keeps the new alarm). On iOS a cancellation that arrives while the notification center is adding a replacement also removes the alarm it was replacing (iOS had already replaced it), so the id is left with no alarm until your next reconcile pass. |
| `cancel` | Cancels `id`. Cancelling an id that is not armed is a no-op, not an error — neither platform can tell those apart. Never throws for a platform refusal: on Android any `RuntimeException` from `AlarmManager` (a refusal, a revoked right, a restarting system server), and a failing lookup of the service itself, is caught and logged under the tag `KmpToolkitScheduler`, and the alarm may stay armed (the call returns nothing, so the failure is not reported). On iOS removing a pending request has no failure channel at all, so there is nothing to catch. It only removes an alarm that has not fired yet; on Android that includes one whose broadcast is on its way: until the receiver has made its check your handler is not called, while a cancel after that finds the handler running. What a fired alarm left on screen stays: on iOS the delivered notification stays in Notification Centre, on Android whatever your handler posted. |
| `cancelAll` | Cancels exactly the ids passed, in order. An empty collection is a no-op. It is **not** "cancel everything". Like `cancel`, it never throws for a platform refusal, and a refusal on one id does not stop the ids after it. The ids are copied first, so a collection you change while it runs does not break it. Like `cancel`, it removes only alarms that have not fired yet. |

## `ScheduledAlarm`

```kotlin
public data class ScheduledAlarm(
    val id: String,
    val type: String,
    val fireAtEpochMillis: Long,
    val notification: AlarmNotification,
    val payload: Map<String, String> = emptyMap(),
    val delivery: AlarmDelivery = AlarmDelivery.Standard,
)
```

| Parameter | Contract |
|---|---|
| `id` | Identity. Replacement and cancellation key on it. **Must not be blank** — an `IllegalArgumentException` is thrown at construction otherwise. On iOS it is the notification-request identifier verbatim, shared with `kmptoolkit-notification`'s ids: do not reuse an alarm's id for a `Notifier.post` or `Notifier.cancel` (see [`05-platform-notes.md`](05-platform-notes.md#ios-1)). |
| `type` | Routing key, matched exactly and case-sensitively against `AlarmHandler.type`. **Must not be blank.** |
| `fireAtEpochMillis` | Milliseconds since the Unix epoch, UTC. A `Long` rather than a date-time type so the module needs no date-time dependency. Past values are accepted. |
| `notification` | What the OS shows. Required because iOS must be given the text at schedule time. |
| `payload` | Carried through to the tap: Android intent extras, iOS `userInfo`. Keys must not collide with `config.alarmIdKey` / `alarmTypeKey`, which share the same flat dictionary on iOS. |
| `delivery` | How the alarm is delivered, see `AlarmDelivery`. Android carries it in the alarm's intent, so the handler receives it back; an alarm armed by an earlier version reads as `Standard`. |

## `AlarmDelivery`

```kotlin
public sealed interface AlarmDelivery {
    public data object Standard : AlarmDelivery
    public data class AlarmClock(
        val whenUnavailable: AlarmClockFallback = AlarmClockFallback.Standard,
    ) : AlarmDelivery
}

public enum class AlarmClockFallback { Standard, Fail }
```

`Standard` is an exact-time alarm. `AlarmClock` is an alarm the system treats as an alarm clock: on Android
`AlarmManager.setAlarmClock`, which needs exact-alarm access on Android 12+. `whenUnavailable` says what `schedule` does
when that cannot be armed: `Standard` arms a standard alarm (`FellBack`), `Fail` changes nothing
(`Failed(AlarmClockNotAvailable)`).

Replacement and cancellation do not depend on the delivery: one id is one alarm, whichever way each was armed.

## `AlarmClockUnavailable`

| Case | Meaning |
|---|---|
| `UnsupportedOsVersion` | The OS version has no alarm-clock mechanism that can be used. |
| `NotConfigured` | iOS: no engine was passed, or the app lacks something the engine needs: an `Info.plist` key or, for an alarm with a snooze or a countdown, a widget extension. |
| `PermissionNotRequested` | The permission has not been asked for; `schedule` never prompts. |
| `PermissionDenied` | Denied. On Android: no exact-alarm access. |
| `LimitReached` | The system accepts no further alarm clocks from this app. |
| `PlatformError(message: String?)` | Another refusal; `message` is for logs only. |

On Android the only reason is `PermissionDenied`. Any other refusal of `AlarmManager` (the 500-alarm cap, a restarting
system server) is `Failed(PlatformError)` for an alarm clock as for a standard alarm, with no fallback, because the
standard call would be refused the same way.

## `AlarmNotification`

```kotlin
public data class AlarmNotification(
    val title: String,
    val body: String,
    val channelId: String,
)
```

Strings you supply, already localized — this module never generates or translates text. No sound
field by design: Android takes the sound from the channel, iOS resolves it through
`AlarmSoundResolver`. The module neither creates nor validates the channel.

## `AlarmScheduleResult`

```kotlin
public sealed interface AlarmScheduleResult {
    public sealed interface Armed : AlarmScheduleResult
    public sealed interface StandardArmed : Armed
    public data object Exact : StandardArmed
    public data class Inexact(val reason: InexactReason) : StandardArmed
    public data object AlarmClock : Armed
    public data class FellBack(val reason: AlarmClockUnavailable, val armed: StandardArmed) : Armed
    public data class Failed(val reason: AlarmFailure) : AlarmScheduleResult
}
```

| Case | Armed? | Produced when |
|---|---|---|
| `Exact` | yes | Android accepted `setExactAndAllowWhileIdle`, or iOS accepted the notification request. |
| `Inexact` | yes | Android could not schedule exactly and fell back to `setAndAllowWhileIdle`. |
| `AlarmClock` | yes | An `AlarmDelivery.AlarmClock` alarm was armed as one. |
| `FellBack` | yes | An alarm clock was asked for with `AlarmClockFallback.Standard` and could not be armed; `armed` is a `StandardArmed`: `Exact` or `Inexact`. If the fallback fails too, the result is `Failed` with the fallback's reason. |
| `Failed` | **no** | Nothing was armed. On Android this includes any `RuntimeException` from `AlarmManager`, not only a refusal. Whatever the platform call died of, including an `Error` that then propagates (an `OutOfMemoryError` while the request is marshalled), the `PendingIntent` slot the call took is released, so a failed call never counts toward the four slots. A refused *replacement* leaves the alarm that was armed exactly as it was, content and time included. On Android an id owns four `PendingIntent` slots, and a retirement that did not happen leaves its slot occupied (the platform refused the cancel, or the process died in the one platform call between arming the new alarm and retiring the old one); when all four are occupied, a further `schedule` of that id answers `Failed(PlatformError)` without touching anything, and `cancel(id)` frees the slots so the id can be scheduled again. |

## `InexactReason`

| Value | Meaning |
|---|---|
| `EXACT_ALARM_PERMISSION_MISSING` | `canScheduleExactAlarms()` was false: the permission is not declared or not granted. |
| `EXACT_ALARM_PERMISSION_REVOKED` | The permission was reported as held and the exact call was still rejected — the Android 12+ check-then-act race, which the caller cannot close. |

Android-only; iOS never returns `Inexact`.

## `AlarmFailure`

| Case | Meaning |
|---|---|
| `NotificationPermissionDenied` | iOS notification authorization is denied, so a scheduled notification would be discarded. Nothing was armed. |
| `SchedulerUnavailable` | The platform scheduling service could not be obtained (`ALARM_SERVICE` returned nothing). Not expected on a healthy device. |
| `AlarmClockNotAvailable(reason: AlarmClockUnavailable)` | An alarm clock was asked for with `AlarmClockFallback.Fail`. Nothing was changed: an earlier alarm of the id stays. |
| `PlatformError(message: String?)` | The platform rejected the request for another reason — e.g. iOS's cap of 64 pending local notifications (checked before adding, because iOS itself drops the excess silently), or Android's 500 concurrent alarms per app. `message` is for logs only: the platform's own untranslated text, or, where the library itself refuses (the iOS pending cap, or an Android id whose four `PendingIntent` slots are all occupied), a fixed English description from this library. It is never shown to a user and is not a stable value to match on. |

## `AlarmHandler`

```kotlin
public interface AlarmHandler {
    public val type: String
    public suspend fun onFire(alarm: ScheduledAlarm)
}
```

**Android only.** Called at fire time on a background dispatcher, inside a broadcast window of
roughly ten seconds; do the minimum and return. It may run in a freshly created process where only
`Application.onCreate` has executed. A throwable escaping `onFire` crashes the process.

## `handlerFor`

```kotlin
public fun Collection<AlarmHandler>.handlerFor(type: String): AlarmHandler?
```

The dispatch rule the receiver uses, public so you can reuse it if you route alarms yourself.
`null` means the alarm is dropped — a fired alarm cannot be retried. If two handlers share a type
(a configuration mistake) the first wins; it is not a priority mechanism.

## `AlarmSchedulerConfig`

```kotlin
public data class AlarmSchedulerConfig(
    val alarmIntentScheme: String? = null,
    val alarmIdKey: String = DEFAULT_ALARM_ID_KEY,   // "alarm_id"
    val alarmTypeKey: String = DEFAULT_ALARM_TYPE_KEY, // "alarm_type"
)
```

These are the identifiers this module writes into a platform artifact that you may change. The six
reserved `kmptoolkit_alarm_*` intent extras (named below) are fixed names the module owns and are not
configurable.

| Parameter | Contract |
|---|---|
| `alarmIntentScheme` | **Android only.** URI scheme for the per-alarm data URI that keeps two alarms' `PendingIntent`s distinct. `null` derives `<applicationId>.alarm`, with characters a URI scheme cannot hold (`_`, non-ASCII) replaced by `-`. A non-null value must be a valid URI scheme. **Keep it stable across app launches and versions**: an alarm armed under an earlier scheme cannot be cancelled or replaced afterwards (cancel is a silent no-op, and scheduling the same id again arms a second alarm). |
| `alarmIdKey` | Key carrying `ScheduledAlarm.id`: an intent extra on Android, a `userInfo` entry on iOS. **Keep it stable across app versions**, like `alarmIntentScheme`: an Android alarm armed under an earlier key is read with the new one at fire time, finds no id, and is dropped without a trace. |
| `alarmTypeKey` | Key carrying `ScheduledAlarm.type`, on the same terms, including keeping it stable across app versions. |

Throws `IllegalArgumentException` at construction if a key is blank, the two keys are equal, a key is
one of the names the module writes into the same Android intent extras (`kmptoolkit_alarm_fire_at`,
`kmptoolkit_alarm_title`, `kmptoolkit_alarm_body`, `kmptoolkit_alarm_channel`,
`kmptoolkit_alarm_payload`, `kmptoolkit_alarm_delivery`; the check applies on iOS too, so a config is portable), or the
scheme is non-null and invalid. There is no iOS background-task id here because the module registers
none — iOS scheduling goes through `UNUserNotificationCenter`.

## `AlarmSoundResolver`

```kotlin
public fun interface AlarmSoundResolver {
    public fun soundFor(channelId: String): String?
}
```

Consumer-supplied SPI, called **only on iOS**, synchronously on the scheduling thread, once per
`schedule`. Returns a bundled sound filename including its extension (`"reminder.caf"`) or `null`
for the platform default. An unresolvable name falls back to the default sound.

## Not public

`AlarmReceiver`, `AlarmIntents`, and the process-scoped handler registration are `internal`. The
receiver is declared in the library's manifest as `exported="false"` and is triggered only by
`PendingIntent`s this module created — see
[`05-platform-notes.md`](05-platform-notes.md#the-broadcast-receiver).
