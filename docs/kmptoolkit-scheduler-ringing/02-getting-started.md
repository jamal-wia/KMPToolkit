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
