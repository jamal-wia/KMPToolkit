plugins {
    id("kmptoolkit.library")
    id("kmptoolkit.publish")
    // Robolectric for androidHostTest only: lets the Android engine be driven on the host JVM.
    id("kmptoolkit.androidtest")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Audio Player")
    pomDescription.set(
        "A headless audio player for shared Kotlin code: one AudioPlayer interface over " +
            "MediaPlayer on Android and AVPlayer on iOS (and, on desktop, the engines of the " +
            "kmptoolkit-audio-player-javafx and -vlcj artifacts), a typed PlayerState flow with the " +
            "position in it, volume, mute, repeat and buffering state, and an explicit release " +
            "contract that makes double-release and use-after-release inert instead of fatal. Pick " +
            "this module if you need to play a sound, a voice message, or a track from common code " +
            "without pulling in ExoPlayer, a UI framework, or a DI container."
    )
}

kotlin {
    android {
        namespace = "io.github.jamal_wia.kmptoolkit.audio.player"
    }

    iosArm64()
    iosSimulatorArm64()

    // A desktop target, under docs/01-architecture.md § "Desktop targets": an audio screen lives in
    // shared code, which could not compile for a desktop build if AudioPlayer, PlayerState and AudioSource
    // existed on only two of its three targets. The desktop engines are not here: they are adapters over
    // the desktop video engines and ship separately as kmptoolkit-audio-player-javafx and
    // kmptoolkit-audio-player-vlcj, so a GPL-licensed runtime reaches only a consumer that asks for it. On
    // the JVM a player comes from createAudioPlayer(engine) or from one of those artifacts' factories.
    jvm()

    sourceSets {
        commonMain.dependencies {
            // api, not implementation: AudioPlayer carries @SubclassOptInRequired(ToolkitInheritanceApi::class),
            // an annotation that lives in kmptoolkit-core, so a consumer needs core on its compile classpath to
            // opt in (kmptoolkit-video-player does the same).
            api(project(":kmptoolkit-core"))
            // api, not implementation: AudioPlayer exposes StateFlow in its own signatures, and
            // createAudioPlayer takes a CoroutineContext, so consumers need coroutines-core on
            // their compile classpath.
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            // Test scope only (never in the published POM): the fake-versus-recording-engine differential runs
            // one scenario table through the player over both doubles, which needs both in one test source set.
            implementation(project(":kmptoolkit-audio-player-testing"))
        }
        // The tests here mostly use their own recording engine; FakePlaybackEngine is covered by its own module's
        // tests and, in test scope only, by the differential of this module.
        //
        // No kotlinx-coroutines-android either: nothing in androidMain touches Dispatchers.Main.
        // MediaPlayer is created on Dispatchers.IO precisely so its callbacks land on the main
        // looper without this module having to own a main dispatcher.
    }
}
