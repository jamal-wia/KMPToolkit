# kmptoolkit-scheduler — Platform notes

What each platform actually does, what it actually guarantees, and what you have to put in your own
app.

## Permissions and manifest entries

### The exact-alarm permission

**This library declares no permission.** Per
[`../01-architecture.md`](../01-architecture.md#android-manifests), a permission in a library
manifest is merged into every consumer's app silently — and this particular one has to be justified
in a Play Store listing, which is not a decision a library gets to make on your behalf.

To get exact alarms on **Android 12 (API 31) and later**, declare one of these in **your app's**
manifest:

| Permission | Granted | Use when |
|---|---|---|
| `SCHEDULE_EXACT_ALARM` | Android 12-13: granted at install. Android 14+: **denied by default** for most new installs of apps targeting API 33+ (also after a restore from backup), so the user grants it in Settings > Apps > *your app* > Alarms & reminders; an app that already had it keeps it when the device upgrades. Revocable at any time. | The user schedules the alarms themselves — reminders, timers, task deadlines. |
| `USE_EXACT_ALARM` | At install, not revocable. | The app's core purpose *is* alarms or calendar-style notifications. Google Play restricts it to those categories and will reject a listing that claims it otherwise. **API 33+ only**: declare `SCHEDULE_EXACT_ALARM` with `android:maxSdkVersion="32"` next to it for Android 12 and 12L. |

Neither is needed below API 31 — the scheduler does not even check there.

**Not declaring either is a supported configuration.** Alarms are still armed, through
`setAndAllowWhileIdle`, and `schedule` returns
`AlarmScheduleResult.Inexact(EXACT_ALARM_PERMISSION_MISSING)` so you can decide what that means for
your feature. Nothing is silently downgraded behind your back.

The permission can also disappear *between* the check and the call — Android 12+ lets the user
revoke it at any moment. That case is caught, the alarm is armed inexactly instead of lost, and the
result is `Inexact(EXACT_ALARM_PERMISSION_REVOKED)`. Both paths are covered by the module's own
Robolectric tests.

Revoking the access deletes the app's exact alarms, alarm clocks included, with no broadcast at that moment; see
[re-arming](03-guide.md#reboot-re-arming).

To send the user to the setting:

```kotlin
startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
```

### Other permissions you may need

Neither is used by this module, but a realistic reminder feature needs both:

- **`POST_NOTIFICATIONS`** (Android 13+) — your `AlarmHandler` posts the notification, so your app
  requests this.
- **`RECEIVE_BOOT_COMPLETED`** — only if you re-arm alarms after a reboot; see
  [Reboot](#reboot) below.

### The broadcast receiver

The library **does** declare one thing:

```xml
<receiver
    android:name="io.github.jamal_wia.kmptoolkit.scheduler.AlarmReceiver"
    android:exported="false" />
```

This is a deliberate exception to "the library manifest stays empty", and it is a different kind of
thing from a permission:

- A `<receiver>` grants the app no capability, requests nothing from the user, and appears in no
  Play Store disclosure.
- `exported="false"` means only this process can trigger it, and in practice only the
  `PendingIntent`s this module creates do.
- The alternative — documenting a `<receiver>` block for every consumer to copy — fails silently
  when someone forgets it: no compile error, no exception, `schedule` still reports success, and
  the alarm simply never arrives. That is the worst possible failure mode for a scheduling library.

The receiver is built by the system with no arguments, so the handlers reach it through one
process-wide registration: the `handlerProvider` (or the handler list) of the **latest**
`createAlarmScheduler` call, kept for the life of the process. It holds only what you pass, so a
provider that captures an `Activity` or another UI object pins it until the process dies; capture
application-scoped objects only.

If you need the alarm broadcast to go somewhere else entirely, do not use the module's receiver:
schedule nothing through it, declare your own receiver, and use `handlerFor` for the dispatch rule.

### iOS

No `Info.plist` entry is required. Notification authorization
(`UNUserNotificationCenter.requestAuthorization`) is your app's job — this module never shows a
system prompt. Scheduling while authorization is **denied** returns
`Failed(NotificationPermissionDenied)` and arms nothing.

`NotDetermined` and `Provisional` are *not* treated as denied: the app may still ask, and
provisional authorization does deliver notifications quietly, so refusing either would throw away
an alarm the OS would have honored.

`AlarmDelivery.AlarmClock` needs an `AlarmClockEngine`; whatever that engine uses (an `Info.plist` usage description,
an authorization of its own) is its requirement, not this module's. If the engine cannot remove an alarm that a new
one replaced or that was cancelled, the old one may fire once more; the next `schedule` or `cancel` of the id retries.

## Delivery guarantees

### Android

The scheduler uses `AlarmManager.setExactAndAllowWhileIdle(RTC_WAKEUP, ...)` when permitted and
`setAndAllowWhileIdle(RTC_WAKEUP, ...)` when not. What that buys you:

- **`setExactAndAllowWhileIdle`** fires at the requested wall-clock time and is exempt from Doze.
  The OS still rate-limits it to roughly one alarm per app per nine minutes when the device is
  idle, so a burst of alarms minutes apart may be spread out.
- **`setAndAllowWhileIdle`** fires during Doze too, but at a time the OS chooses within its own
  window — expect drift of minutes, not hours. It is used instead of plain `set` precisely for
  that: plain `set` is deferred to the next Doze maintenance window and can land hours late.
- **`RTC_WAKEUP`** wakes the device, and the time base is wall-clock — so changing the system clock
  or time zone moves the alarm. If your reminder is "07:00 local time", re-schedule on
  `ACTION_TIMEZONE_CHANGED`.

- **`setAlarmClock`** (`AlarmDelivery.AlarmClock`) is what Android documents as never adjusted: the system leaves
  low-power modes to deliver it, and it is not subject to the nine-minute rate limit above. It needs the same exact-alarm
  access, the user may see it as their next alarm, and it costs battery. It is still an `AlarmManager` alarm: reboot,
  force-stop, the 500-alarm cap and a vendor's power manager apply to it too.

What breaks delivery entirely:

- **Reboot.** All alarms are dropped. See below.
- **Too many alarms.** Since Android 12 an app holding 500 alarms at once is refused further ones;
  `schedule` returns `Failed(PlatformError)`.
- **Force-stop.** The user stopping the app from Settings cancels its alarms until the app is
  launched again.
- **App standby buckets and battery saver.** A rarely used app is throttled; `AllowWhileIdle`
  mitigates but does not remove this.
- **Aggressive OEM battery management** (Xiaomi, Huawei, Samsung and others) can suppress alarms for
  apps the user has not whitelisted. Nothing in the Android API can override it.

### A refused or interrupted cancel

When a `schedule` replaces an alarm, the new alarm is armed first and the old one is cancelled
after. If `AlarmManager` refuses that cancel (a `SecurityException` or `IllegalStateException`,
logged under the tag `KmpToolkitScheduler`), `schedule` still reports the new alarm, and the old one stays armed and may fire once more.
`cancel(id)` is the same: a refusal is logged (same tag) and the alarm may stay armed. A process death in the
one-call window between arming the new alarm and retiring the old one has the same result: the old
alarm stays armed and may fire once more, and the next successful `schedule` or `cancel` of the id
retires it.

- An id owns four `PendingIntent` slots. The new alarm goes into a slot the id does not occupy, and a
  retirement that did not happen (refused by the platform, or cut short by a process death) leaves its
  slot occupied.
- When all four slots are occupied (three replacements in a row whose cancel was refused or interrupted, with no successful
  `schedule` or `cancel` of the id in between), a further `schedule` of that id answers
  `Failed(PlatformError)` and changes nothing: the armed alarm stays exactly as it was. A healthy
  `schedule` does not recover it, because the newest alarm cannot be told from the stale ones.
- Recovery is `cancel(id)`, then `schedule` again. Between the two calls no alarm is armed for that
  id, and if `cancel` is refused again the id stays saturated.

What does **not** break delivery: an **app update**. Android keeps a package's alarms when the
package is replaced. They are addressed to a receiver class, though — so if the update removed the
class an alarm was armed for (typically: moving from an app's own receiver onto this module's), the
alarm still fires but reaches nothing. Re-arm on `ACTION_MY_PACKAGE_REPLACED` in that release.

Ids with an unpaired surrogate (for example an id cut from text in the middle of an emoji) get a
different data URI since 4.0.0, so two such ids that differ only in those characters are now two
alarms. An alarm armed for such an id by 3.0.x is still found: `schedule` retires it once the new
alarm is armed, and `cancel` / `cancelAll` remove it. The lookup uses the old URI, so in 4.0.0 it may
also retire a 3.0.x alarm that 3.0.x already treated as the same alarm.

At fire time your `AlarmHandler` runs inside `goAsync()`, which keeps the process alive for roughly
ten seconds. It is enough to post a notification or enqueue `WorkManager`; it is not enough for
network calls.

### iOS

There is **no code execution** at fire time. `UNUserNotificationCenter` presents the notification you
supplied at schedule time, and that is the entire mechanism — nothing of yours runs, so nothing can
be computed, localized, or decided then. This is not a limitation of this module; iOS has no
alarm-style API that runs a killed app's code, and `BGTaskScheduler` (which the module deliberately
does not use) offers opportunistic background execution, not a wall-clock trigger.

Practical consequences:

- **At most 64 pending local notifications per app.** iOS itself keeps only the soonest-firing 64
  and silently discards the rest — `addNotificationRequest` reports no error (Apple documents this
  on the `UILocalNotification` page, and the behavior has carried over to `UserNotifications`).
  Because the OS never says so, `IosAlarmScheduler` checks before adding: it reads the pending
  requests and, if 64 *other* identifiers are already pending, returns
  `Failed(PlatformError(...))` without adding. Re-scheduling an identifier that is already pending
  replaces it and is not counted, so it still succeeds at the cap. The count covers every pending local
  notification of the app, including ones created by your own code or another library, not only this
  scheduler's. The authorization check, the cap check and the add run under one process-wide lock, and
  `cancel` / `cancelAll` take the same lock (`cancelAll` copies its ids when it is called, before waiting for it), so concurrent `schedule` calls through this library
  cannot overshoot and a `cancel` of an id can never be overtaken by a `schedule` of it that was
  already in flight (the alarm is never left armed after `cancel` returned); notifications added by code outside it are not serialised
  with it and can still push the total past 64. Schedule a rolling window rather than
  a year of reminders.

- **Refusals are values, not exceptions.** `UNUserNotificationCenter` reports through completion
  handlers: a denied authorization becomes `Failed(NotificationPermissionDenied)`, the cap and an
  `NSError` from `addNotificationRequest` become `Failed(PlatformError)`, and removing pending
  requests cannot fail. Unlike Android, nothing is caught: an exception thrown by your
  `AlarmSoundResolver` is your code's failure and propagates out of `schedule`, with nothing armed
  and the lock released. A cancellation that arrives while the notification center is adding a
  replacement also removes the alarm it was replacing (iOS had already replaced it), so the id is
  left with no alarm until your next reconcile pass.
- **Delivery is at the requested time**, subject to the usual system discretion (Focus modes,
  Scheduled Summary, Do Not Disturb can delay or bundle the *presentation*).
- **The text is frozen.** Language changes after scheduling do not update pending notifications;
  re-schedule them.
- **A trigger in the past is clamped** to one second from now, because iOS rejects a non-positive
  interval outright. A missed reminder therefore appears immediately rather than throwing.
- **`cancel` removes pending requests only.** A notification already delivered stays in Notification
  Centre. To clear it too (for example on logout), call
  `UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers:)` with the same ids;
  the request identifier is the alarm id verbatim.
- **The alarm id is shared with the notifier.** [`kmptoolkit-notification`](../kmptoolkit-notification/05-platform-notes.md)
  uses its notification id verbatim as the request identifier too, so on iOS a `Notifier.post` or
  `Notifier.cancel` with the id of a pending alarm discards that alarm (`post` replaces it with an
  immediate notification, `cancel` removes it), and an alarm that fires replaces a notification the
  notifier is showing under the same id. Give alarms and notifications distinct ids. Android keeps the
  two apart, so the collision exists only on iOS, provided the handler posts its reminder tagged, as
  [`02-getting-started.md`](02-getting-started.md#3-write-a-handler-android) does: an untagged `notify`
  under `id.hashCode()` is the key the notifier's 2.x migration sweep removes.
- `Exact` on iOS means "the OS accepted the request for that instant" — it is not the same
  guarantee as an Android exact alarm, because it is a presentation, not an execution.

## Reboot

Android drops every alarm on reboot; iOS keeps pending local notifications across reboot.

This module re-arms nothing on either platform, and stores nothing that would let it. Re-arming is
the consumer's job because the consumer is the only one who has the list of alarms that should
exist, and the only one who knows whether they are still wanted after the device was off for a
week. The mechanics — a `RECEIVE_BOOT_COMPLETED` receiver that re-schedules from your own storage —
are a dozen lines and are spelled out in [`03-guide.md`](03-guide.md#reboot-re-arming).

Putting that receiver in the library would mean merging `RECEIVE_BOOT_COMPLETED` into every
consumer's manifest (exactly what this repository forbids) and adding a persistence layer to a
module whose entire value is not having one.

## Behavior that is identical on both platforms

Everything in `commonMain`: the shape of `ScheduledAlarm` and its blank-id/blank-type validation,
`AlarmSchedulerConfig` validation, replacement-by-id semantics, `cancel` being a no-op for an
unarmed id, `cancelAll` cancelling exactly the ids passed, and the `handlerFor` dispatch rule. One
shared test suite runs against both targets.
