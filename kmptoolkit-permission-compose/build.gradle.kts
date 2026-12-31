plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.compose")
    id("kmptoolkit.publish")
    id("kmptoolkit.androidtest")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Permission Compose")
    pomDescription.set(
        "Compose Multiplatform wiring for kmptoolkit-permission: rememberPermissionRequestFlow keeps " +
            "a PermissionRequestFlow across recreation and process death and refreshes it on resume, " +
            "and PermissionExplanationHost calls your own UI while the flow waits for an explanation. " +
            "It ships no UI and no copy. Split from kmptoolkit-permission so the base module stays " +
            "plain Kotlin."
    )
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.permission.compose"
        // Compiled with 37.1 for the Compose UI of its host tests alone. What it ships needs only the Compose
        // runtime, so consumers are asked for the same level as by the modules without Compose.
        aarMetadata {
            minCompileSdk {
                version = release(libs.versions.compileSdk.get().toInt())
            }
        }
    }

    // No jvm(): kmptoolkit-permission has none.
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":kmptoolkit-permission"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.runtime.saveable)
            implementation(libs.androidx.lifecycle.runtime.compose)
        }
        commonTest.dependencies {
            implementation(project(":kmptoolkit-permission-testing"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // The Compose UI tests are written once, in src/uiTest, and compiled into the Android host
        // tests and the iOS simulator tests; each side adds a thin subclass.
        androidHostTest {
            kotlin.srcDir("src/uiTest/kotlin")
            dependencies {
                implementation(libs.compose.ui.test)
                // ComponentActivity for the Robolectric Compose test host and the recreation test.
                implementation(project.dependencies.platform(libs.androidx.compose.bom))
                implementation(libs.androidx.compose.ui.test.manifest)
                implementation(libs.androidx.activity.compose)
            }
        }
        iosTest {
            kotlin.srcDir("src/uiTest/kotlin")
            dependencies {
                implementation(libs.compose.ui.test)
            }
        }
    }
}
