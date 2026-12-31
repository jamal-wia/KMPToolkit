// Not published, and deliberately not named kmptoolkit-*: the BOM must not list it. The multiplatform half of :sample —
// the Audio Lab screen (plan F3), the hand-run device checks of the audio capture release, and the permission
// explanation and alarm ringing screens (Android and iOS only). Android runs them from the
// :sample app, the desktop from this module's `run` task, iOS from the sample/ios-host Xcode project.
//
// A module of its own because AGP 9 does not let the Android application plugin share a module with the Kotlin
// Multiplatform plugin; :sample stays the Android application, so the publication smoke commands are unchanged.
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    id("kmptoolkit.compose")
    id("kmptoolkit.synchygiene") // the sync-hygiene scan reaches every module with Kotlin sources
    id("kmptoolkit.testguard") // replaces a test worker after 200 classes and ends one that runs out of memory
}

// The same switch as sample/build.gradle.kts: after a release, resolve by coordinate from Maven Central.
val usePublishedArtifacts: Boolean = providers.gradleProperty("usePublishedArtifacts").isPresent
val publishedVersion: String = providers.gradleProperty("kmptoolkit.version").get()

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.sample.lab"
        compileSdk {
            version = release(libs.versions.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.composeCompileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.minSdk.get().toInt()
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }

    jvm("desktop") {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        // Debug only: the lab is never shipped, and release links would lengthen every `build` by minutes.
        target.binaries.framework(listOf(NativeBuildType.DEBUG)) {
            baseName = "SampleShared"
            isStatic = true
            // The host app builds AlarmKitOptions with its own App Intents in Swift.
            if (usePublishedArtifacts) {
                export("io.github.jamal-wia:kmptoolkit-scheduler-ringing:$publishedVersion")
            } else {
                export(project.dependencies.project(":kmptoolkit-scheduler-ringing"))
            }
        }
        target.compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions.optIn.addAll(
                    "kotlinx.cinterop.ExperimentalForeignApi",
                    "kotlinx.cinterop.BetaInteropApi",
                )
            }
        }
    }

    // Declared explicitly, because the manual edges of mobileMain below would otherwise switch the default template off.
    applyDefaultHierarchyTemplate()

    sourceSets {
        // Android and iOS: the permission and alarm screens. Neither module has a desktop target.
        val mobileMain = create("mobileMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.compose.runtime.saveable)
                // api: the Android application builds the controller, the scheduler and the ringing.
                if (usePublishedArtifacts) {
                    api("io.github.jamal-wia:kmptoolkit-scheduler-ringing:$publishedVersion")
                } else {
                    api(project(":kmptoolkit-scheduler-ringing"))
                }
                if (usePublishedArtifacts) {
                    api("io.github.jamal-wia:kmptoolkit-permission:$publishedVersion")
                    api("io.github.jamal-wia:kmptoolkit-permission-compose:$publishedVersion")
                } else {
                    api(project(":kmptoolkit-permission"))
                    api(project(":kmptoolkit-permission-compose"))
                }
            }
        }
        androidMain.get().dependsOn(mobileMain)
        iosMain.get().dependsOn(mobileMain)
        commonMain.dependencies {
            // api: the Android application implements LabPlatform against these types.
            if (usePublishedArtifacts) {
                val bom = project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:$publishedVersion")
                api(bom)
                api("io.github.jamal-wia:kmptoolkit-audio-recorder")
                api("io.github.jamal-wia:kmptoolkit-audio-player")
                api("io.github.jamal-wia:kmptoolkit-files")
            } else {
                api(project(":kmptoolkit-audio-recorder"))
                api(project(":kmptoolkit-audio-player"))
                api(project(":kmptoolkit-files"))
            }
            api(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            // The fakes the lab is driven with in its own tests.
            if (usePublishedArtifacts) {
                implementation("io.github.jamal-wia:kmptoolkit-audio-recorder-testing")
                implementation("io.github.jamal-wia:kmptoolkit-audio-player-testing")
                implementation("io.github.jamal-wia:kmptoolkit-files-testing")
            } else {
                implementation(project(":kmptoolkit-audio-recorder-testing"))
                implementation(project(":kmptoolkit-audio-player-testing"))
                implementation(project(":kmptoolkit-files-testing"))
            }
        }
        getByName("desktopMain") {
            dependencies {
                // Desktop only: Android and iOS encode Opus with the system's codec.
                if (usePublishedArtifacts) {
                    implementation("io.github.jamal-wia:kmptoolkit-audio-recorder-opus:$publishedVersion")
                } else {
                    implementation(project(":kmptoolkit-audio-recorder-opus"))
                }
            }
        }
    }
}

// ChecklistReleasingTest reads the release document: without this input an edit of it would not rerun the test.
tasks.withType<Test>().matching { it.name == "desktopTest" }.configureEach {
    inputs.file(rootProject.file("RELEASING.md")).withPathSensitivity(PathSensitivity.RELATIVE)
}

// `./gradlew :sample:shared:run`. JDK 25 by default, so the native desktop backends of the recorder and of live playback
// (FFM, JDK 22+) can be checked; native access is granted or they stay silent about it with a JVM warning.
// -Paudiolab.jdk=21 runs the lab as a JDK 21 consumer would (rows M1/W1/L1); -Paudiolab.javaHome=<path> picks a JDK by hand.
val labJdk: Int = providers.gradleProperty("audiolab.jdk").orNull?.toInt() ?: 25

// Resolved only when the lab is run or packaged: resolving a toolchain at configuration would make every Gradle
// invocation of the repository need that JDK.
val labJavaHome: Provider<String> = providers.gradleProperty("audiolab.javaHome").orElse(
    javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(labJdk)) }
        .map { it.metadata.installationPath.asFile.absolutePath },
)
gradle.taskGraph.whenReady {
    val labTasks: List<Task> = allTasks.filter { task: Task ->
        task.project === project && (task.name.startsWith("run") || task.name.contains("Distributable"))
    }
    if (labTasks.isNotEmpty()) {
        val home: String = labJavaHome.get()
        compose.desktop.application.javaHome = home
        // The plugin's `run` task takes its executable when it is created, which is before this point.
        val launcher: String = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        labTasks.filterIsInstance<JavaExec>().forEach { it.setExecutable(File(home, "bin/$launcher")) }
    }
}

compose.desktop {
    application {
        mainClass = "io.github.jamal_wia.kmptoolkit.sample.lab.MainKt"
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        // ./gradlew :sample:shared:run -Paudiolab.backend=JAVA_SOUND
        providers.gradleProperty("audiolab.backend").orNull?.let { jvmArgs("-Daudiolab.backend=$it") }
        nativeDistributions {
            packageName = "AudioLab"
            macOS {
                bundleID = "io.github.jamal-wia.kmptoolkit.sample"
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSMicrophoneUsageDescription</key>
                        <string>Audio Lab records the microphone for the device checks.</string>
                        <key>NSAudioCaptureUsageDescription</key>
                        <string>Audio Lab records what the Mac plays for the device checks.</string>
                    """.trimIndent()
                }
            }
        }
    }
}
