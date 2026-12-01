plugins {
    // JVM only: this artifact adapts a desktop video engine, so it exists only where those engines do.
    // See build-logic's JvmLibraryConventionPlugin.
    id("kmptoolkit.library.jvm")
    id("kmptoolkit.publish")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Audio Player Video Bridge")
    pomDescription.set(
        "Internal plumbing of kmptoolkit-audio-player-javafx and -vlcj; not meant to be depended on directly."
    )
}

kotlin {
    sourceSets {
        jvmMain.dependencies {
            // api: videoBackedPlaybackEngine returns the audio module's PlaybackEngine.
            api(project(":kmptoolkit-audio-player"))
            // implementation: the video types stay out of a consumer's compile classpath; the one function that
            // takes a VideoPlaybackEngine is @ToolkitInternalApi and is called only by the engine artifacts, which
            // depend on the video modules themselves.
            implementation(project(":kmptoolkit-video-player"))
        }
        jvmTest.dependencies {
            implementation(project(":kmptoolkit-video-player-testing"))
            implementation(libs.kotlinx.coroutines.test)
            // Not published; the stateCell delegate behind the scripted engine's cross-thread knobs.
            implementation(project(":test-support"))
        }
    }
}
