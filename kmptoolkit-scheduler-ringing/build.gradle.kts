plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.publish")
    id("kmptoolkit.androidtest")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Scheduler Ringing")
    pomDescription.set(
        "Alarms that ring until stopped, with stop and snooze, on top of kmptoolkit-scheduler, " +
            "for Android and iOS. Pick this module if your app is woken by an alarm clock, not only " +
            "reminded by a notification; for plain exact-time alarms kmptoolkit-scheduler is enough."
    )
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.scheduler.ringing"
    }

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // api: ScheduledAlarm and Flow are part of this module's own public API.
            api(project(":kmptoolkit-scheduler"))
            api(libs.kotlinx.coroutines.core)
        }
        androidHostTest.dependencies {
            implementation(project(":kmptoolkit-scheduler-testing"))
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
