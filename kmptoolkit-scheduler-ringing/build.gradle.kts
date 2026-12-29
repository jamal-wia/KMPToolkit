plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.publish")
    id("kmptoolkit.androidtest")
    id("kmptoolkit.swiftshim")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Scheduler Ringing")
    pomDescription.set(
        "Alarms that ring until stopped, with stop and snooze, on top of kmptoolkit-scheduler, " +
            "for Android and iOS. Pick this module if your app is woken by an alarm clock, not only " +
            "reminded by a notification; for plain exact-time alarms kmptoolkit-scheduler is enough."
    )
}

// The Swift code over AlarmKit, which Kotlin/Native cannot import. AlarmKit is weak: apps start before iOS 26.
swiftShim {
    moduleName.set("KMPTAlarmKitShim")
    packageName.set("io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim")
    weakFrameworks.set(listOf("AlarmKit", "AppIntents", "ActivityKit"))
    frameworks.set(listOf("SwiftUI"))
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.scheduler.ringing"
        // The theme of the built-in ringing screen.
        androidResources {
            enable = true
        }
    }

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // api: the public interfaces carry @SubclassOptInRequired(ToolkitInheritanceApi::class), so a
            // consumer needs core on its compile classpath to opt in.
            api(project(":kmptoolkit-core"))
            // api: ScheduledAlarm and Flow are part of this module's own public API.
            api(project(":kmptoolkit-scheduler"))
            api(libs.kotlinx.coroutines.core)
        }
        iosTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        androidHostTest.dependencies {
            implementation(project(":kmptoolkit-scheduler-testing"))
            // The fake is compared with the real transitions (RingFakeFidelityTest).
            implementation(project(":kmptoolkit-scheduler-ringing-testing"))
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
