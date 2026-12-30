plugins {
    // JVM only: Android and iOS encode Opus with the system's own codec. See build-logic's JvmLibraryConventionPlugin.
    id("kmptoolkit.library.jvm")
    id("kmptoolkit.publish")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Audio Recorder — desktop Opus")
    pomDescription.set(
        "Opus (.opus) recording for kmptoolkit-audio-recorder on desktop JVMs: pass OpusEncoding to " +
            "createAudioRecorder(). The encoder is Concentus (com.plasmoverse:concentus), a pure-Java port of " +
            "libopus under the BSD-3-Clause licence; an application that redistributes it must include the " +
            "Concentus notice. This artifact itself is MIT-licensed."
    )
}

kotlin {
    sourceSets {
        jvmMain.dependencies {
            // api: OpusEncoding is a DesktopEncoder, which the recorder's factory takes.
            api(project(":kmptoolkit-audio-recorder"))
            implementation(libs.concentus)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
            // The decoder of the library verifies what the encoder wrote.
            implementation(libs.concentus)
            implementation(project(":kmptoolkit-audio-recorder-testing"))
            implementation(project(":kmptoolkit-files-testing"))
        }
    }
}
