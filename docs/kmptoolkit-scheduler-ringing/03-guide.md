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

After an Android reboot a pending snooze is gone, like every armed alarm. To restore it, the app has to schedule the snooze as it
was armed, id and payload included; arming it under the alarm's id would replace the next occurrence.

## Android: how an alarm rings

The handler checks what the app may do and starts the ring service. The newest alarm makes the sound and the vibration;
every ringing alarm has its own notification with its buttons, and ending one passes the sound to the next. A silent
alarm mutes nothing. The same id firing twice is one ring.

`AndroidRingOptions`, passed as `RingPresentation.platform`, chooses the sound, a fade-in, the vibration, the screen and
a limit. The sound is alarm audio at the user's alarm volume, which the library never changes; during a call it is
quieter. A sound that cannot be played, or is not ready within five seconds, gives way to the system alarm, the ringtone
and then a generated tone.

A ring goes on until it is stopped, snoozed, cancelled or its limit passes. A swiped-away notification is posted again.
If Android kills the process, the ring comes back with it, its limit starting again, and `Started` is told once more.
A reboot ends it.

## Android: when the service may not run

Without the foreground-service permissions, without exact-alarm access on Android 14 and later, or when the system
refuses the start (which Android 12 and 13 normally do without exact-alarm access), a notification on the fallback channel rings instead: the system plays the alarm sound and repeats
it until the user answers or opens the notification shade. Stop and snooze work, and the listener gets `Degraded` with
`onlyNotification = true`. On Android 8 and later the system takes such a notification away when a `Stop` limit passes;
a limit that snoozes works only while the process runs. With notifications, or the fallback channel, off as well nothing
can be shown or played: the alarm does not ring, and `Stopped` with `NothingToShow` follows `Degraded`.

With notifications off and the service able to run, it rings for one minute at most: nobody could stop it.

## Android: the built-in ringing screen

An alarm takes the screen by default (`RingScreen.BuiltIn`): the time, `title`, `body` and the snooze and stop buttons of
its `RingPresentation`, over the lock screen, with the display turned on. It follows the newest ringing alarm, also
across a rotation; touching an older alarm's notification shows that one. The buttons stay in place below the scrolling
texts, side by side in a low window, and ignore touches for half a second after the screen changes to another alarm. It closes when nothing is left to show, however the alarms ended. Leaving
it does not stop the alarm. With a blank `stopLabel` a touch of the screen stops.

The buttons take `tintArgb`. For everything else, define the style the screen uses in your app's resources; yours
replaces the library's:

```xml
<style name="KMPToolkitRingingScreen" parent="@android:style/Theme.DeviceDefault.Light.NoActionBar">
    <!-- A light background needs dark status bar icons, which this parent does not ask for. -->
    <item name="android:windowLightStatusBar">true</item>
    <item name="android:windowBackground">@color/alarm_background</item>
    <item name="android:textAppearanceLarge">@style/AlarmTitle</item>
    <item name="android:textAppearanceMedium">@style/AlarmBody</item>
    <item name="android:buttonStyle">@style/AlarmButton</item>
</style>
```

For the navigation bar, add `android:windowLightNavigationBar` = `true` to the style in `values-v27`. The library's own
style is dark whatever the system theme; to follow the system, define yours in `values` and `values-night`.

Keep an action bar off in it. Android shows the screen over the lock screen or an idle device; while the device is in use
it shows a heads-up notification instead, which opens the screen when touched.

## Android: your own ringing screen

```kotlin
val screen: PendingIntent = PendingIntent.getActivity(
    context, 0, Intent(context, RingingActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
)
presentation.copy(platform = AndroidRingOptions(screen = RingScreen.Custom(screen)))
```

The activity draws `ringing.ringing` and answers with `ringing.stop(id)` and `ringing.snooze(id)`; it sets
`showWhenLocked` and `turnScreenOn` itself (window flags before Android 8.1). Leaving it does not stop the alarm.

Close it when an alarm it showed has left the list, not merely because the list is empty: after the process was killed
the screen can start before the ring is back, and a fallback notification of a dead process has no ring at all.

For such an alarm, one not in the list, offer only stop and close after the call: `ringing.stop(id)` silences its
notification, without a `Stopped` event, while `ringing.snooze(id)` returns `false` and arms nothing. The built-in screen
can also snooze it.

## Android: the system's "next alarm"

A snooze reaches the scheduler under its own id, so give a show-intent resolver the alarm as you know it:

```kotlin
AlarmShowIntentResolver { armed -> editAlarmIntent(ringing.originalOf(armed).id) }
```

## Android: after a reboot

Re-arm the alarms from your own list. For a pending snooze, keep `AlarmRingingEvent.Snoozed.snooze` when you are told of
it, and schedule it again as it is while `untilEpochMillis` is still ahead. Drop it when you are told `Started` with
`ringing.alarm.fireAtEpochMillis` equal to the saved `untilEpochMillis` (the snooze itself rings), when a newer
`Snoozed` replaces it, or when you cancel the id. Keep it on `Stopped`: that ends one ring, and a pending snooze stays
armed, as when the next occurrence rings and is stopped during a snooze.

## Repeating alarms

The shared API arms one occurrence. The two platforms repeat differently, so give your shared code one interface and
implement it per platform:

```kotlin
interface DailyAlarm {
    /** Arms `id` to ring every day at this time; `false` if it was not armed as an alarm clock. */
    suspend fun arm(id: String, hour: Int, minute: Int): Boolean
}
```

**Android** arms the next occurrence, and the one after it when that rings:

```kotlin
class AndroidDailyAlarm(private val scheduler: () -> AlarmScheduler) : DailyAlarm {
    override suspend fun arm(id: String, hour: Int, minute: Int): Boolean {
        val next: Calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_MONTH, 1)
        }
        val result: AlarmScheduleResult = scheduler().schedule(
            ScheduledAlarm(
                id = id,
                type = "wake-up",
                fireAtEpochMillis = next.timeInMillis,
                notification = AlarmNotification(title = "Wake up", body = "", channelId = "alarms"),
                delivery = AlarmDelivery.AlarmClock(),
            ),
        )
        return result == AlarmScheduleResult.AlarmClock
    }
}
```

Re-arm from the listener you pass to `createAlarmRinging`:

```kotlin
AlarmRingingListener { event: AlarmRingingEvent ->
    if (event is AlarmRingingEvent.Started) {
        val time = myAlarms.timeOf(event.id) // your own storage
        dailyAlarm.arm(event.id, time.hour, time.minute)
    }
}
```

Compute the next occurrence from your own time of day and the current time, **never from `fireAtEpochMillis`**:
`Started` is also told for a snoozed ring, whose fire time is the snooze's, and again when a ring is resumed after its
process died. Delivery of events is best effort, so also arm your alarms when the app starts, and after a reboot and a
time-zone change (`ACTION_TIMEZONE_CHANGED`).

**iOS** runs no app code when an alarm alerts, so AlarmKit itself has to repeat:

```kotlin
// iosMain
class IosDailyAlarm(
    private val ringing: IosAlarmRinging,
    private val presentation: RingPresentation,
) : DailyAlarm {
    override suspend fun arm(id: String, hour: Int, minute: Int): Boolean = ringing.schedule(
        AlarmKitAlarm(
            id = id,
            schedule = AlarmKitSchedule.Daytime(hour, minute, weekdays = AlarmKitWeekday.entries.toSet()),
            presentation = presentation,
        ),
    ) == null
}
```

It has no notification fallback: before iOS 26 it answers `UnsupportedOsVersion` and nothing is armed.

## Texts and language

The library has no text. `RingPresentationResolver` is asked when the alarm fires on Android, so the language the user
has by then applies, and when the alarm is scheduled on iOS.

## iOS (AlarmKit)

The alarm is drawn by the system: a title, a stop button and at most one more button. There is no body text, no app code
runs when it alerts, and how long it sounds is the system's choice.

`stop`, `snooze` and `cancel` act as in the table above. `isRinging` and `alarms` are live only while the app's process
runs.

The library stores nothing, and iOS gives the app no reboot signal. When the app starts, compare `alarms` with your own
list and schedule what is missing.

Arming and these calls run on the caller's thread and talk to the system, so arm a long list off the main thread.

When an alarm clock cannot be armed, the scheduler falls back to one notification or fails, as the alarm's
`AlarmClockFallback` says:

| Reason | When |
|---|---|
| `UnsupportedOsVersion` | Before iOS 26. |
| `NotConfigured` | No usage description, or a snooze or countdown without a widget extension. |
| `PermissionNotRequested` / `PermissionDenied` | The AlarmKit authorization. |
| `LimitReached` | The system accepts no more alarms. An alarm armed earlier under the id stays. |
| `PlatformError` | Anything else AlarmKit answered. |

The fallback is a notification, so iOS shows it only if the app may post notifications: ask for that too, or use
`AlarmClockFallback.Fail`.

### Replacing an alarm

A replacement is armed beside the old alarm and the old one is removed afterwards, so a refusal keeps the old one; this
holds for `IosAlarmRinging.schedule` over a notification the scheduler armed under the id too. An old
alarm that is alerting or snoozed is left to finish: scheduling tomorrow's occurrence while today's is snoozed keeps both.
A weekly alarm is removed whole, whatever it is doing. Use `AlarmRinging.cancel` to remove everything of an id.

### Widget extension (iOS)

AlarmKit shows a countdown, a snooze included, through a widget extension of the app. Without one the system may drop the
alarm instead of alerting, so the library refuses such an alarm. Add a Widget Extension target in Xcode with a Live
Activity, and set `NSSupportsLiveActivities` to `YES` in the **app's** `Info.plist`. The metadata type must have this
name and this field:

```swift
import ActivityKit
import AlarmKit
import SwiftUI
import WidgetKit

@available(iOS 26.0, *)
struct KMPTAlarmMetadata: AlarmMetadata {
    let values: [String: String]
}

@available(iOS 26.0, *)
struct AlarmLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: AlarmAttributes<KMPTAlarmMetadata>.self) { context in
            AlarmCountdownView(attributes: context.attributes, state: context.state)
                .padding()
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.center) {
                    AlarmCountdownView(attributes: context.attributes, state: context.state)
                }
            } compactLeading: {
                Image(systemName: "alarm")
            } compactTrailing: {
                AlarmRemainingView(state: context.state)
            } minimal: {
                Image(systemName: "alarm")
            }
            .keylineTint(context.attributes.tintColor)
        }
    }
}

@available(iOS 26.0, *)
struct AlarmCountdownView: View {
    let attributes: AlarmAttributes<KMPTAlarmMetadata>
    let state: AlarmPresentationState

    var body: some View {
        VStack {
            if case .paused = state.mode, let paused = attributes.presentation.paused {
                Text(paused.title)
            } else if let countdown = attributes.presentation.countdown {
                Text(countdown.title)
            }
            AlarmRemainingView(state: state)
        }
        .foregroundStyle(attributes.tintColor)
    }
}

@available(iOS 26.0, *)
struct AlarmRemainingView: View {
    let state: AlarmPresentationState

    var body: some View {
        if case .countdown(let countdown) = state.mode {
            Text(timerInterval: Date.now...max(Date.now, countdown.fireDate))
                .monospacedDigit()
        }
    }
}

@main
struct AlarmWidgets: WidgetBundle {
    var body: some Widget {
        if #available(iOS 26.0, *) {
            AlarmLiveActivity()
        }
    }
}
```

Already have a widget extension? Add only `AlarmLiveActivity()` to your bundle, inside
`if #available(iOS 26.0, *)`. The library only sees that the app has a widget extension, so make sure the alarm's Live
Activity is in it.

Buttons that pause or cancel from the widget are the app's own App Intents, which call `AlarmManager.shared` with the alarm's `state.alarmID`.

`context.attributes.metadata?.values` holds the alarm's payload and its id under `kmptoolkit_alarm_id`.

### Intents

An intent runs app code from the alarm's buttons. It must be a `LiveActivityIntent` of the app target; an intent compiled
into a library is not found by the system. So Swift makes the intent, and Kotlin puts it into `AlarmKitOptions`.

Let your shared resolver take the options of the platform:

```kotlin
// commonMain
fun alarmPresentations(
    texts: AlarmTexts, // your own strings
    platformOptions: (ScheduledAlarm) -> RingPlatformOptions?,
): RingPresentationResolver = RingPresentationResolver { alarm: ScheduledAlarm ->
    RingPresentation(title = alarm.notification.title, stopLabel = texts.stop, platform = platformOptions(alarm))
}
```

Android passes `{ AndroidRingOptions(fadeIn = 30.seconds) }`, for example. On iOS the factory asks the host app for
the intent:

```kotlin
// iosMain
class IosAlarms(texts: AlarmTexts, stopIntent: (String) -> Any?) {
    val scheduler: AlarmScheduler
    val ringing: IosAlarmRinging = createAlarmRinging(
        scheduler = { scheduler },
        presentation = alarmPresentations(texts) { alarm -> AlarmKitOptions(stopIntent = stopIntent(alarm.id)) },
    )

    init {
        scheduler = createAlarmScheduler(alarmClockEngine = ringing.engine)
    }
}
```

```swift
import AppIntents
import Shared // your Kotlin framework

@available(iOS 17.0, *)
struct AlarmStoppedIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Alarm stopped"
    @Parameter(title: "Id") var id: String
    init() {}
    init(id: String) { self.id = id }
    func perform() async throws -> some IntentResult { .result() }
}

let alarms = IosAlarms(texts: texts, stopIntent: { (id: String) -> Any? in
    if #available(iOS 17.0, *) { return AlarmStoppedIntent(id: id) }
    return nil
})
```

Swift does not name a type of the library here, so the framework needs no `export(...)`. To build `AlarmKitOptions` in
Swift instead, declare the dependency as `api` and `export(...)`
`io.github.jamal-wia:kmptoolkit-scheduler-ringing` from the framework. With Kotlin 2.5.0 the framework link then
prints `C-interop library cannot be used in -Xexport-library` for the module's `swiftShim` library. It is about the
embedded Swift shim and is harmless: `AlarmKitOptions` is still exported.

Do not treat `stopIntent` as "the alarm ended": not every dismissal runs it.

### The full AlarmKit set

`IosAlarmRinging.schedule(AlarmKitAlarm)` arms what the shared API cannot express: a time of day, weekly repetition, a
countdown before the alert, a timer, pause and resume. Such an alarm has no notification fallback. With a pre-alert
countdown, the scheduled time is when the countdown starts, and the alert follows it. An `AlarmScheduler` alarm alerts at
its fire time and ignores `preAlert`.

```kotlin
ringing.schedule(
    AlarmKitAlarm(
        id = "weekdays",
        schedule = AlarmKitSchedule.Daytime(
            hour = 7,
            minute = 30,
            weekdays = setOf(AlarmKitWeekday.Monday, AlarmKitWeekday.Friday),
        ),
        presentation = RingPresentation(title = texts.title, stopLabel = texts.stop),
    ),
)
```

### Which alarm is yours

`alarms` lists UUIDs. Match them against every slot of the ids you know:

```kotlin
// iosMain
fun statesById(knownIds: List<String>, alarms: List<AlarmKitAlarmState>): List<Pair<String, AlarmKitState>> {
    val idByUuid: Map<String, String> = knownIds
        .flatMap { id -> List(ALARM_KIT_SLOTS) { slot -> alarmKitIdentifier(id, slot) to id } }
        .toMap()
    return alarms.mapNotNull { alarm -> idByUuid[alarm.uuid]?.let { id -> id to alarm.state } }
}
```

### With `kmptoolkit-permission`

`IosPermission.Alarms` needs the app to hand it the authorization. Over the ringing it is:

```kotlin
class RingingAlarmAuthorization(private val ringing: IosAlarmRinging) : IosAlarmAuthorization {
    override suspend fun status(): IosAlarmAuthorizationStatus = ringing.authorization.first().toPermission()

    override suspend fun request(): IosAlarmAuthorizationStatus = ringing.requestAuthorization().toPermission()

    private fun AlarmKitAuthorization.toPermission(): IosAlarmAuthorizationStatus = when (this) {
        AlarmKitAuthorization.Authorized -> IosAlarmAuthorizationStatus.Authorized
        AlarmKitAuthorization.NotDetermined -> IosAlarmAuthorizationStatus.NotDetermined
        AlarmKitAuthorization.Denied, AlarmKitAuthorization.Unsupported -> IosAlarmAuthorizationStatus.Denied
    }
}
```
