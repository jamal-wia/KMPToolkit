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
        snooze = RingSnooze(label = texts.snooze, duration = 9.minutes),
    )
}
```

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
                channel = RingChannel(id = "alarm", name = getString(R.string.alarm_channel)),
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

Declare the permissions of the [platform notes](05-platform-notes.md), ask the user for notifications, and schedule an
alarm clock of that type:

```kotlin
scheduler.schedule(
    ScheduledAlarm(
        id = "weekday",
        type = "wake-up",
        fireAtEpochMillis = at,
        notification = AlarmNotification(title = "Wake up", body = "", channelId = "alarm"),
        delivery = AlarmDelivery.AlarmClock(),
    ),
)
```

## iOS

Add the usage description to the app's `Info.plist`; without it nothing is scheduled:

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

Then schedule an alarm clock as usual:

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
```

An alarm with a snooze or a countdown also needs a [widget extension](03-guide.md#widget-extension-ios).
