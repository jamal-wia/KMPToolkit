# kmptoolkit-scheduler — Guide

Everything past the first working alarm: what to do with a degraded result, who owns the list of
alarms, how a fired alarm reaches your code, and the mistakes that are silent in production.

## Owning the desired state

The scheduler is stateless on purpose. It cannot list what is armed, cannot answer "is `reminder-7`
still scheduled?", and cannot restore anything. Every non-trivial consumer therefore keeps its own
table of the alarms that *ought* to exist — id, fire time, and whatever the notification needs —
and treats the OS as a cache of that table.

That table is what lets you:

- cancel precisely (`cancelAll(store.allIds())`),
- re-arm after a reboot,
- reconcile after the app was force-stopped, restored from a backup, or offline for a week,
- and answer product questions the OS cannot ("show the user their upcoming reminders").

A reconcile pass is usually the simplest correct design: on every app start, cancel everything the
table says is stale and re-schedule everything still in the future. Re-scheduling an id that is
already armed replaces it, so a reconcile pass is idempotent and cheap.

## Choosing a delivery

`ScheduledAlarm.delivery` is set per alarm:

| Delivery | Use for | Android | iOS |
|---|---|---|---|
| `AlarmDelivery.Standard` (default) | reminders, nudges, deadlines | `setExactAndAllowWhileIdle` | local notification |
| `AlarmDelivery.AlarmClock()` | something the user set as an alarm and expects to wake them | `setAlarmClock` | your `AlarmClockEngine` |

An alarm clock is the strongest request Android has: the system does not move it and leaves low-power modes to
deliver it. It is also visible (the system may show it as the next alarm, and tapping that opens your
`AlarmShowIntentResolver`'s intent, the launcher activity by default) and it costs battery, so do not use it for
ordinary reminders. It is **not** a promise: a force-stop or reboot still drops it, and a vendor's power manager may
still interfere. It does not ring by itself either; see [the ringing recipe](#ringing-android).

When it cannot be armed, `whenUnavailable` decides: `AlarmClockFallback.Standard` (default) arms the standard alarm
and answers `FellBack(reason, armed)`; `AlarmClockFallback.Fail` changes nothing and answers
`Failed(AlarmClockNotAvailable(reason))`.

```kotlin
val result: AlarmScheduleResult = scheduler.schedule(
    alarm.copy(delivery = AlarmDelivery.AlarmClock(whenUnavailable = AlarmClockFallback.Fail)),
)
```

## Alarm clocks on iOS

A local notification is silenced by Focus and the mute switch; an alarm clock needs another mechanism (AlarmKit, iOS
26+), which is Swift-only and which this module does not include. Pass your own `AlarmClockEngine` to use one:

```kotlin
val scheduler: AlarmScheduler = createAlarmScheduler(alarmClockEngine = MyAlarmClockEngine())
```

Without an engine every alarm clock is `NotConfigured`: with the default fallback it is armed as a notification and
answered `FellBack(NotConfigured, Exact)`.

The engine arms and cancels, the scheduler does the rest: one id is one alarm across the engine and the notifications
(the new one is armed first, then the other kind is removed), `cancel` clears both, and an alarm the engine takes needs
neither notification permission nor one of the 64 pending places. The engine must not prompt for its permission from
`schedule`; request it where it makes sense in your app and answer `PermissionNotRequested` until then. Its contract is
in the [API reference](04-api-reference.md#alarmclockengine-ios). If a later version of your app stops passing an engine,
cancel its alarms first: a scheduler without it cannot remove them.

## Ringing (Android)

The library arms the alarm and runs your handler; ringing is the handler's job, or that of
[`kmptoolkit-scheduler-ringing`](../kmptoolkit-scheduler-ringing/01-overview.md), which rings until stopped.

To do it by hand: a high-importance channel with the
alarm audio usage, a full-screen notification of category alarm, stop and snooze are enough for most apps. Your app
declares `POST_NOTIFICATIONS` (and requests it) and `USE_FULL_SCREEN_INTENT`; since Android 14 the latter is not granted
to every app, and without it the notification shows as a heads-up (`kmptoolkit-permission` has
`FullScreenNotifications`). Android keeps a channel's sound as first created, so use a channel only alarms post to.

```kotlin
class RingingAlarmHandler(private val context: Context) : AlarmHandler {

    override val type: String = "WAKE_UP"

    override suspend fun onFire(alarm: ScheduledAlarm) {
        val manager: NotificationManagerCompat = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(alarm.notification.channelId, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.alarm_channel_name))
                .setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
                )
                .build(),
        )
        val screen: PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, RingingActivity::class.java).setData(Uri.fromParts("alarm", alarm.id, null)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = NotificationCompat.Builder(context, alarm.notification.channelId)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(alarm.notification.title)
            .setContentText(alarm.notification.body)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(screen, true)
            .setContentIntent(screen)
            .setOngoing(true)
            .build()
        // Keep the sound repeating until the user answers.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        if (manager.areNotificationsEnabled()) manager.notify(alarm.id, RINGING_NOTIFICATION_ID, notification)
    }

    companion object {
        const val RINGING_NOTIFICATION_ID: Int = 3
    }
}
```

In `RingingActivity` (which needs `android:showWhenLocked` and `android:turnScreenOn` in the manifest, or the matching
`Activity` calls), stop and snooze are:

```kotlin
fun stop(context: Context, id: String) {
    NotificationManagerCompat.from(context).cancel(id, RingingAlarmHandler.RINGING_NOTIFICATION_ID)
}

private const val SNOOZE_SUFFIX: String = "#snooze"

suspend fun snooze(context: Context, scheduler: AlarmScheduler, alarm: ScheduledAlarm): AlarmScheduleResult {
    // An id of its own: a snooze under the alarm's id would replace tomorrow's occurrence, if that is already
    // armed. A snooze that rings and is snoozed again keeps the same one.
    val snoozeId: String = alarm.id.removeSuffix(SNOOZE_SUFFIX) + SNOOZE_SUFFIX
    val result: AlarmScheduleResult = scheduler.schedule(
        alarm.copy(id = snoozeId, fireAtEpochMillis = System.currentTimeMillis() + SNOOZE_MILLIS),
    )
    // Arm first, then silence: if nothing was armed, the alarm keeps ringing.
    if (result is AlarmScheduleResult.Armed) stop(context, alarm.id)
    return result
}
```

Put what `snooze` needs (id, type, texts, channel) into the activity's intent, or read it from your own alarm table by
the id. `alarm.copy` keeps the delivery, so a snoozed alarm clock stays one. Pass `stop` the id that is ringing, tell the
user when `snooze` answers `Failed`, and when the user deletes an alarm cancel both ids:
`scheduler.cancelAll(listOf(id, id + "#snooze"))`.

For ringing that must outlive the notification's own sound (a volume ramp, vibration patterns, a long melody), start a
foreground service from `onFire`; an exact alarm is one of the cases in which Android allows that from the background.
The service type and its permission are your app's choice and declaration.

## Deciding what to do about an inexact result

`schedule` returns these shapes:

| Result | Armed? | Meaning |
|---|---|---|
| `AlarmScheduleResult.Exact` | yes | Fires at the requested instant. |
| `AlarmScheduleResult.Inexact(reason)` | yes | Fires, but the OS may delay it — typically minutes. |
| `AlarmScheduleResult.AlarmClock` | yes | Armed as an alarm clock, as asked. |
| `AlarmScheduleResult.FellBack(reason, armed)` | yes | No alarm clock; `armed` (`Exact` or `Inexact`) was armed instead. |
| `AlarmScheduleResult.Failed(reason)` | no | Nothing new will fire. |

`Exact`, `Inexact`, `AlarmClock` and `FellBack` are all `AlarmScheduleResult.Armed`.

`Inexact` is the interesting one, and only you can judge it:

- A daily study nudge is fine ten minutes late. Record the downgrade, move on.
- A medication reminder is not. Surface it: explain that exact alarms are off and send the user to
  the system setting (`ACTION_REQUEST_SCHEDULE_EXACT_ALARM`). The alarm *is* armed meanwhile, so
  the user is not left with nothing while they decide.

Both `InexactReason` values mean the same thing to the user — no exact-alarm permission — but they
happen at different moments: `EXACT_ALARM_PERMISSION_MISSING` is "we checked and it was not
granted", `EXACT_ALARM_PERMISSION_REVOKED` is "it was granted when we checked and gone a moment
later", which Android 12+ genuinely allows. Treat them identically in the UI; the distinction is
for your logs.

`Failed(NotificationPermissionDenied)` on iOS is worth handling explicitly: the alarm did **not**
get armed, so the reminder simply will not happen until the user authorizes notifications.

## How a fired alarm reaches your code (Android)

1. `AlarmManager` fires the `PendingIntent` this module armed.
2. The library's `AlarmReceiver` — declared in the library manifest, `exported="false"` — receives
   the broadcast and rebuilds the `ScheduledAlarm` from the intent.
3. It finds the handler whose `type` equals the alarm's `type` and calls `onFire` on a background
   dispatcher inside `goAsync()`.

The alarm is dropped silently if no handler claims its type, or if no scheduler has been created in
this process yet. Neither logs, throws, or retries — there is no way to un-fire an alarm.

That last case is the one that bites: **create the scheduler in `Application.onCreate`.** Handlers
are registered as part of creating it, and an alarm can fire in a process created for that alarm
alone.

## Handlers that need the scheduler (Android)

A handler often has to schedule something itself — the next occurrence of a repeating reminder, a
follow-up nudge. It then depends on the scheduler, while the list overload wants every handler
before the scheduler exists. In a DI container that is a cycle, and it fails when the graph is
resolved. Pass a provider instead of a list:

```kotlin
val schedulerModule = module {
    single<AlarmScheduler> {
        createAlarmScheduler(androidContext(), handlerProvider = { getAll<AlarmHandler>() })
    }
    single { DailyReminderHandler(scheduler = get()) } bind AlarmHandler::class
}
```

The provider is called on a background thread each time an alarm fires, never while the scheduler is
being created, and whatever it returns then decides which handler runs. Keep it a cheap lookup that
cannot throw. The eager-creation rule does not change: resolve the scheduler in
`Application.onCreate` (`get<AlarmScheduler>()` right after `startKoin`), because the provider is
registered only when the scheduler is created.

## iOS is a different mechanism, not a different implementation

On iOS nothing of yours runs at fire time. The OS shows the notification you handed it when you
scheduled. Consequences you have to design around:

- **The text is frozen at schedule time.** If the user switches language, an already-scheduled
  notification keeps the old copy. Re-schedule your alarms when the app's language changes.
- **`AlarmHandler` is never called.** Anything you would have computed at fire time must either be
  computed in advance or deferred to the tap.
- **`payload` is all the tap handler gets.** Put the routing information there, ideally under the
  same keys your remote pushes use so one tap handler serves both.

## Sounds

`AlarmNotification` has no sound field. On Android the sound belongs to the notification channel
you created. On iOS the scheduler asks your `AlarmSoundResolver` for a bundled filename per alarm,
keyed by `channelId` — so the same channel vocabulary drives both platforms and the sound is
configured in exactly one place.

```kotlin
createAlarmScheduler(
    soundResolver = AlarmSoundResolver { channelId ->
        when (channelId) {
            "reminders" -> "reminder.caf"
            "alerts" -> "alert.caf"
            else -> null // platform default
        }
    },
)
```

## Reboot re-arming

Android drops every alarm on reboot, and this module re-arms nothing — it has no storage to re-arm
from. Because you already keep the desired-state table, the fix is short and lives in your app:

```xml
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<receiver android:name=".ReArmAlarmsReceiver" android:exported="false">
    <intent-filter>
        <action android:name="android.intent.action.BOOT_COMPLETED" />
    </intent-filter>
</receiver>
```

```kotlin
class ReArmAlarmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                reminderStore.upcoming().forEach { scheduler.schedule(it.toAlarm()) }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
```

The same pass belongs in a receiver of `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` (Android
12+, sent when the access is **granted**): revoking exact-alarm access deletes the app's exact alarms, alarm clocks
included, with no broadcast at that moment, so re-scheduling on grant is what brings them back.

```xml
<receiver android:name=".ReArmOnExactAccessReceiver" android:exported="false">
    <intent-filter>
        <action android:name="android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" />
    </intent-filter>
</receiver>
```

This deliberately stays in your app: the permission would otherwise be merged into every consumer's
manifest, and only you know which alarms are still wanted after however long the device was off.

## Choosing ids and types

- **`id`** is identity. Same id twice means "replace", not "add" — that is the mechanism for
  editing a reminder's time. Derive it from your own domain key (`"reminder-$reminderId"`), never
  from the fire time, or moving a reminder leaves the old alarm armed. If `schedule` keeps
  answering `Failed(PlatformError)` for one id, `cancel(id)` and schedule again.
- **`type`** is routing. One stable value per feature, matched exactly and case-sensitively against
  `AlarmHandler.type`. It is not a category for display.

## Common mistakes

- **Creating the scheduler lazily.** Handlers register when the scheduler is created; an alarm that
  fires first finds none and is dropped. `Application.onCreate`, always.
- **Two `createAlarmScheduler` calls with different handler lists.** The last one wins — the first
  list stops receiving alarms. Pass every handler to one call.
- **A handler list that contains a handler needing the scheduler.** Resolving the list builds the
  handler, which needs the scheduler, which is still being built. Use the `handlerProvider` overload.
- **Renaming the receiver an app used before adopting this module.** An armed alarm names its
  receiver class. After an app update switches from your own receiver to this module's, alarms armed
  by the old version still fire — at a class that no longer exists, so nothing runs. Re-arm from
  `ACTION_MY_PACKAGE_REPLACED` exactly as you re-arm after a reboot.
- **Treating the result as a boolean.** `Inexact` is armed; `Failed` is not. Collapsing them either
  hides a downgrade or invents a failure that did not happen.
- **Changing `alarmIntentScheme` between app versions.** Alarms armed under the earlier scheme can no
  longer be cancelled or replaced: `cancel` is a silent no-op and a new `schedule` of the same id arms
  a second alarm. Pick a scheme once and keep it.
- **Changing `alarmIdKey` or `alarmTypeKey` between app versions.** An alarm armed under the earlier
  key names is read with the new ones when it fires, finds no id or type, and is dropped without a
  trace. Keep both stable, like the scheme.
- **Expecting `cancelAll()` to clear everything.** It cancels exactly the ids you pass. There is no
  "cancel all mine" on Android. Like `cancel`, it removes only alarms that have not fired yet: on iOS a
  notification already delivered stays in Notification Centre (see the iOS notes in
  [`05-platform-notes.md`](05-platform-notes.md) for how to clear it, for example on logout).
- **Assuming an alarm survives force-stop or reboot.** Neither is true on Android. Reconcile at
  startup and re-arm at boot.
- **Scheduling hundreds of alarms on iOS.** At most 64 pending local notifications per app: iOS
  keeps the soonest 64 and silently drops the rest, so the scheduler refuses a 65th new identifier
  with `Failed(PlatformError(...))` instead of reporting `Exact`. The count includes every pending local
  notification of the app, not only this scheduler's. Schedule a rolling window, not a year of
  reminders (see [`05-platform-notes.md`](05-platform-notes.md) for the source and verification
  status).
- **Localizing at fire time on iOS.** There is no fire time on iOS. Re-schedule on language change.

## Read next

- [`04-api-reference.md`](04-api-reference.md) — the exact contract of every symbol
- [`05-platform-notes.md`](05-platform-notes.md) — permissions, manifest, delivery guarantees
- [`06-testing.md`](06-testing.md) — asserting your scheduling logic without a device
