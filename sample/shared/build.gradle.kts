// Not published, and deliberately not named kmptoolkit-*: the BOM must not list it. The multiplatform half of :sample —
// the Audio Lab screen (plan F3), the hand-run device checks of the audio capture release. Android runs it from the
// :sample app, the desktop from this module's `run` task, iOS from the sample/ios-host Xcode project.
//
// A module of its own because AGP 9 does not let the Android application plugin share a module with the Kotlin
// Multiplatform plugin; :sample stays the Android application, so the publication smoke commands are unchanged.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    id("kmptoolkit.compose")
    id("kmptoolkit.synchygiene") // the sync-hygiene scan reaches every module with Kotlin sources
}

// The same switch as sample/build.gradle.kts: after a release, resolve by coordinate from Maven Central.
val usePublishedArtifacts: Boolean = providers.gradleProperty("usePublishedArtifacts").isPresent
val publishedVersion: String = providers.gradleProperty("kmptoolkit.version").get()

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.sample.lab"
        compileSdk = libs.versions.compileSdk.get().toInt()
        minSdk = libs.versions.minSdk.get().toInt()
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }

    jvm("desktop") {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "SampleShared"
            isStatic = true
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

    sourceSets {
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
        }
        getByName("desktopMain") {
            dependencies {
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

// `./gradlew :sample:shared:run`. JDK 25, so the native desktop backends of the recorder and of live playback
// (FFM, JDK 22+) can be checked; native access is granted or they stay silent about it with a JVM warning.
compose.desktop {
    application {
        mainClass = "io.github.jamal_wia.kmptoolkit.sample.lab.MainKt"
        javaHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
            .get().metadata.installationPath.asFile.absolutePath
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        // ./gradlew :sample:shared:run -Paudiolab.backend=JavaSound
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
