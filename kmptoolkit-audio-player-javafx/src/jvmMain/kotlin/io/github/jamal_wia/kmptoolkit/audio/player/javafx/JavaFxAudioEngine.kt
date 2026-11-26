@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.bridge.videoBackedPlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import io.github.jamal_wia.kmptoolkit.video.player.javafx.createJavaFxVideoEngine
import kotlin.time.Duration.Companion.milliseconds

/** The ready timeout handed to the video engine: unbounded, so the common `loadTimeout` is the only deadline (plan 2.6). */
internal const val ENGINE_READY_TIMEOUT_MS: Long = Long.MAX_VALUE

/** The rate range of `javafx.scene.media.MediaPlayer`. */
internal val JAVAFX_SPEED_RANGE: ClosedFloatingPointRange<Float> = 0f..8f

/**
 * Builds the engine of [createJavaFxAudioPlayer]. [videoEngine] is the seam of the tests: they see the class loader and
 * the ready timeout the engine is built with.
 */
internal fun javaFxAudioEngine(
    classLoader: ClassLoader?,
    assetDirectories: List<String>,
    videoEngine: (ClassLoader, Long) -> VideoPlaybackEngine = ::createJavaFxVideoEngine,
): PlaybackEngine {
    val loader: ClassLoader = resolveClassLoader(classLoader)
    return videoBackedPlaybackEngine(
        video = videoEngine(loader, ENGINE_READY_TIMEOUT_MS),
        classLoader = loader,
        assetDirectories = assetDirectories.toList(),
        supportedSpeedRange = JAVAFX_SPEED_RANGE,
        mapFailure = ::mapJavaFxFailure,
    )
}

internal fun resolveClassLoader(explicit: ClassLoader?): ClassLoader =
    explicit
        ?: Thread.currentThread().contextClassLoader
        ?: JavaFxAudioPlayerException::class.java.classLoader

/**
 * Maps what the JavaFX video engine throws to the audio side's types, so no video type reaches a consumer. Anything not
 * listed (`FileNotFoundException`, `MediaException`, ...) passes unchanged.
 */
internal fun mapJavaFxFailure(failure: Throwable): Throwable = when (failure) {
    is JavaFxVideoPlayerException.RuntimeUnavailable ->
        JavaFxAudioPlayerException.RuntimeUnavailable(failure.cause ?: failure)
    is JavaFxVideoPlayerException.LoadTimedOut ->
        // Defensive: the engine's ready timer is disabled, so this cannot fire.
        AudioPlayerLoadTimeoutException(failure.timeoutMs.milliseconds)
    is VideoPlayerReleasedException -> AudioPlayerReleasedException()
    else -> failure
}
