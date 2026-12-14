// Not published. The framework of the broadcast upload extension of sample/ios-host: the recorder's
// BroadcastAudioForwarder and nothing else. Kept apart from :sample:shared because an extension has a memory cap of
// about 50 MB, which a framework carrying Compose would not fit.
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("kmptoolkit.synchygiene") // the sync-hygiene scan reaches every module with Kotlin sources
}

val usePublishedArtifacts: Boolean = providers.gradleProperty("usePublishedArtifacts").isPresent
val publishedVersion: String = providers.gradleProperty("kmptoolkit.version").get()

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        // Debug only: the lab is never shipped, and release links would lengthen every `build` by minutes.
        target.binaries.framework(listOf(NativeBuildType.DEBUG)) {
            baseName = "SampleBroadcast"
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
            if (usePublishedArtifacts) {
                implementation("io.github.jamal-wia:kmptoolkit-audio-recorder:$publishedVersion")
            } else {
                implementation(project(":kmptoolkit-audio-recorder"))
            }
        }
    }
}
