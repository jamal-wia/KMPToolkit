# Getting started

Add the module to the shared source set. It brings `kmptoolkit-scheduler` with it.

```kotlin
commonMain.dependencies {
    implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
    implementation("io.github.jamal-wia:kmptoolkit-scheduler-ringing")
}
```

Describe how an alarm looks. The strings are your own, already localized:

```kotlin
val presentations = RingPresentationResolver { alarm: ScheduledAlarm ->
    RingPresentation(
        title = alarm.notification.title,
        stopLabel = texts.stop,
    )
}
```

The `notification` of a scheduled alarm is what the iOS fallback shows. On Android a ringing alarm takes its texts and
its channel from the presentation and the ringing's config; the notification's title and body are used only if the
resolver throws.

## Android

Create the ringing and then the scheduler in `Application.onCreate`: an alarm, a notification button or a restarted
service may be the first thing a new process runs.

```kotlin
class App : Application() {
    lateinit var ringing: AndroidAlarmRinging
    lateinit var scheduler: AlarmScheduler

    override fun onCreate() {
        super.onCreate()
        ringing = createAlarmRinging(
            context = this,
            scheduler = { scheduler },
            config = AndroidAlarmRingingConfig(
                channel = RingChannel(id = "alarm-ringing", name = getString(R.string.alarm_channel)),
                fallbackChannel = RingChannel(id = "alarm-fallback", name = getString(R.string.alarm_fallback_channel)),
                notificationId = 4100,
                smallIcon = R.drawable.ic_alarm,
            ),
            presentation = presentations,
        )
        scheduler = createAlarmScheduler(this, handlers = listOf(ringing.handler(type = "wake-up")))
    }
}
```

Declare the permissions in your app's manifest; the library declares none. What each one is for is in the
[platform notes](05-platform-notes.md#permissions).

```xml
<!-- An alarm, timer or calendar app. Any other app: only SCHEDULE_EXACT_ALARM, without maxSdkVersion. -->
<uses-permission android:name="android.permission.USE_EXACT_ALARM" />
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" android:maxSdkVersion="32" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />
<uses-permission android:name="android.permission.VIBRATE" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
```

Then ask the user for what a manifest does not grant: notifications, exact alarms (denied by default on Android 14+
for an app with only `SCHEDULE_EXACT_ALARM`) and the full screen. Without exact-alarm access an alarm does not ring in
full. With [`kmptoolkit-permission`](../kmptoolkit-permission/02-getting-started.md), on a user's action:

```kotlin
suspend fun askForAlarmAccess(permissions: PermissionController, ringing: AlarmRinging): Set<RingingProblem> {
    permissions.request(CommonPermission.Notifications)
    permissions.request(AndroidPermission.ExactAlarm)
    permissions.request(AndroidPermission.FullScreenNotifications)
    return ringing.readiness() // empty when nothing is missing
}
```

Without that module, request `POST_NOTIFICATIONS` (13+) as any runtime permission and open
`Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM` (12+) and `Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` (14+,
with a `package:` URI of your app).

Schedule an alarm clock of that type:

```kotlin
scheduler.schedule(
    ScheduledAlarm(
        id = "weekday",
        type = "wake-up",
        fireAtEpochMillis = at,
        notification = AlarmNotification(title = "Wake up", body = "", channelId = "alarms"),
        delivery = AlarmDelivery.AlarmClock(),
    ),
)
```

## iOS

Building for iOS needs **Xcode 27.0 or newer** and Kotlin 2.5.0 or newer; the app may still target iOS 15.

Add the usage description to the app's `Info.plist`; without it no alarm clock is armed:

```xml
<key>NSAlarmKitUsageDescription</key>
<string>Rings your wake-up alarms.</string>
```

Create the ringing and give its engine to the scheduler:

```kotlin
lateinit var scheduler: AlarmScheduler
val ringing: IosAlarmRinging = createAlarmRinging({ scheduler }, presentations)
scheduler = createAlarmScheduler(alarmClockEngine = ringing.engine)
```

Ask for the authorization at a moment that makes sense to the user; scheduling never does:

```kotlin
ringing.requestAuthorization()
```

**Ask for notifications too.** Before iOS 26, and when AlarmKit refuses, an alarm clock falls back to one notification,
which iOS shows only if the app may post notifications. Request `CommonPermission.Notifications` of
`kmptoolkit-permission`, or call `UNUserNotificationCenter.requestAuthorization`. An app for which a mere notification
is worse than nothing schedules with `AlarmDelivery.AlarmClock(whenUnavailable = AlarmClockFallback.Fail)` instead.

Then schedule an alarm clock as usual, and look at the answer:

```kotlin
val result: AlarmScheduleResult = scheduler.schedule(
    ScheduledAlarm(
        id = "wake-up",
        type = "wake-up",
        fireAtEpochMillis = wakeUpAt,
        notification = AlarmNotification(title = texts.title, body = texts.body, channelId = "alarms"),
        delivery = AlarmDelivery.AlarmClock(),
    ),
)
when (result) {
    AlarmScheduleResult.AlarmClock -> Unit // It will ring.
    // One notification instead: tell the user. `result.reason` says why.
    is AlarmScheduleResult.FellBack -> showAlarmWillNotRing(result.reason, ringing.readiness())
    else -> showAlarmNotSet(result)
}
```

`NotConfigured` has more than one cause: `readiness()` tells a missing usage description from a missing widget
extension.

## Snooze

Add a snooze to the presentation:

```kotlin
RingPresentation(
    title = alarm.notification.title,
    stopLabel = texts.stop,
    snooze = RingSnooze(label = texts.snooze, duration = 9.minutes),
)
```

Android needs nothing else. **On iOS add the [widget extension](03-guide.md#widget-extension-ios) first**: without it
an alarm with a snooze is not armed as an alarm clock at all, and falls back with `NotConfigured`.
