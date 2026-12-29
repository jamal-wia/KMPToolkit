plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.publish")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Scheduler Ringing Testing")
    pomDescription.set(
        "Test fixtures for kmptoolkit-scheduler-ringing: FakeAlarmRinging, an in-memory " +
            "AlarmRinging that rings when a test says so, records stop, snooze and cancel, and " +
            "scripts a refused snooze and the problems of a device. Pick this module as a " +
            "testImplementation dependency alongside kmptoolkit-scheduler-ringing to test your " +
            "alarm screens and logic without a device."
    )
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.scheduler.ringing.testing"
    }

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // api: FakeAlarmRinging implements AlarmRinging, so its types are part of this API.
            api(project(":kmptoolkit-scheduler-ringing"))
        }
        commonTest.dependencies {
            implementation(project(":kmptoolkit-scheduler-testing"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
