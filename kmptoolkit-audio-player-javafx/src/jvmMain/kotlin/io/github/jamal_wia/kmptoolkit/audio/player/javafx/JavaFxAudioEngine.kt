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

/** The package root of every video-player type; none of them may reach a consumer, not even through a cause. */
private const val VIDEO_PACKAGE_ROOT: String = "io.github.jamal_wia.kmptoolkit.video"

/** Longest cause chain [withoutVideoTypes] follows; a longer or cyclic chain is cut there. */
private const val MAX_CAUSE_DEPTH: Int = 16

/**
 * Maps what the JavaFX video engine throws to the audio side's types, so no video type reaches a consumer, neither as
 * the error nor anywhere in its cause chain. Anything not listed (`FileNotFoundException`, `MediaException`, ...) passes
 * unchanged unless it is itself a video type, which becomes a plain exception (see [withoutVideoTypes]).
 */
internal fun mapJavaFxFailure(failure: Throwable): Throwable = when (failure) {
    is JavaFxVideoPlayerException.RuntimeUnavailable ->
        JavaFxAudioPlayerException.RuntimeUnavailable(withoutVideoTypes(failure.cause ?: failure))
    is JavaFxVideoPlayerException.LoadTimedOut ->
        // Defensive: the engine's ready timer is disabled, so this cannot fire.
        AudioPlayerLoadTimeoutException(failure.timeoutMs.milliseconds)
    is VideoPlayerReleasedException -> AudioPlayerReleasedException()
    else -> withoutVideoTypes(failure)
}

/**
 * Returns [failure] unchanged when no throwable of its cause chain is a video type. Otherwise a video throwable is
 * replaced by an [IllegalStateException] that keeps its message and stack trace, and its cause is cleaned the same way.
 */
internal fun withoutVideoTypes(failure: Throwable, depth: Int = 0): Throwable {
    val cause: Throwable? = failure.cause
    val isVideo: Boolean = failure.javaClass.name.startsWith(VIDEO_PACKAGE_ROOT)
    if (depth >= MAX_CAUSE_DEPTH) return if (isVideo) plainCopy(failure, null) else failure
    val cleanCause: Throwable? = cause?.let { withoutVideoTypes(it, depth + 1) }
    return when {
        isVideo -> plainCopy(failure, cleanCause)
        cleanCause === cause -> failure
        // A non-video throwable over a video cause cannot have its cause replaced; wrap it in a plain one.
        else -> plainCopy(failure, cleanCause, "${failure.javaClass.name}: ${failure.message}")
    }
}

private fun plainCopy(source: Throwable, cause: Throwable?, message: String? = source.message): Throwable {
    val copy = IllegalStateException(message ?: source.javaClass.simpleName, cause)
    copy.stackTrace = source.stackTrace
    return copy
}
