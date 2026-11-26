package io.github.jamal_wia.kmptoolkit.core

/**
 * Marks a public interface that only KMPToolkit implements — `AudioPlayer`, `VideoPlayer` and the
 * controls scope in `kmptoolkit-video-player-compose`. Consumers use these types freely; they do
 * not implement them, because a new abstract member may be added in any release, and a class
 * outside the library implementing the interface would then no longer compile or link.
 *
 * Implementing such an interface requires opting in to this annotation, which is an explicit
 * acceptance of that risk. There should be no need: to test code that consumes a player, build a
 * real one over the module's scriptable engine —
 * `createAudioPlayer(FakePlaybackEngine())` from `kmptoolkit-audio-player-testing`,
 * `createVideoPlayer(FakeVideoPlaybackEngine())` from `kmptoolkit-video-player-testing`; a video
 * controls scope comes from the Compose `VideoPlayer`'s `controls` slot or from
 * `rememberVideoControlsScope`.
 *
 * @since 7.0.0
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Implemented by KMPToolkit only: new abstract members may be added in any release. " +
        "Use the library's own implementation (for a test double, createAudioPlayer over " +
        "FakePlaybackEngine from kmptoolkit-audio-player-testing, or createVideoPlayer over " +
        "FakeVideoPlaybackEngine from kmptoolkit-video-player-testing; for a VideoControlsScope, " +
        "the controls slot or rememberVideoControlsScope).",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class ToolkitInheritanceApi
