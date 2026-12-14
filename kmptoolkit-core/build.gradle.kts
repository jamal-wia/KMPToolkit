plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.publish")
    // Robolectric for the Android audio owners (ShadowAudioManager).
    id("kmptoolkit.androidtest")
    // The `ffm` compilation of the jvm target: the native desktop audio hosts, loaded by name on JDK 22+.
    id("kmptoolkit.ffm")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Core")
    pomDescription.set(
        "Internal support artifact of the KMPToolkit suite: the cross-module internal API marker, " +
            "the state-machine lock the suite's players and recorder share, the shared iOS audio " +
            "session and engine, the owners of the process-wide Android audio settings and the " +
            "desktop audio host. Not meant to be " +
            "depended on directly — it is pulled in transitively by the modules that need it, and " +
            "nothing in it carries a compatibility promise."
    )
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.core"
    }

    // The cinterop helper that catches the Objective-C exceptions of AVFAudio (see the .def files).
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        val cinterops = target.compilations.getByName("main").cinterops
        cinterops.create("audioGraph")
        // The player tap of app-audio capture, written in C to stay off the Kotlin runtime.
        cinterops.create("appAudioTap")
    }

    // jvm() because kmptoolkit-video-player publishes a jvm target and depends on this module;
    // see docs/01-architecture.md § "Desktop targets".
    jvm()

    sourceSets {
        iosMain.dependencies {
            // api: the audio-session coordinator exposes its events as a Flow.
            api(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            // api: DesktopAudioHost.devices is a StateFlow.
            api(libs.kotlinx.coroutines.core)
        }
        // The tests of the native hosts (src/jvmFfmTest, run by jvmTestFfm on a JDK 25 launcher).
        getByName("jvmFfmTest").dependencies {
            // This is not a KGP test compilation, so kotlin-test is not mapped to its JUnit variant on its own.
            implementation(kotlin("test-junit"))
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
