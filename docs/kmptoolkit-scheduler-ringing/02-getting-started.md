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
