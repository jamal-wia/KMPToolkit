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
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.time.Duration.Companion.milliseconds

/** The ready timeout handed to the video engine: unbounded, so the common `loadTimeout` is the only deadline (plan 2.6). */
internal const val ENGINE_READY_TIMEOUT_MS: Long = Long.MAX_VALUE

/** The rate range of `javafx.scene.media.MediaPlayer`. */
internal val JAVAFX_SPEED_RANGE: ClosedFloatingPointRange<Float> = 0f..8f

/**
 * Builds the engine of [createJavaFxAudioPlayer]. [videoEngine] is the seam of the tests: they see the asset class
 * loader and the ready timeout the engine is built with. `null` is the JavaFX video engine, built over
 * [AssetAnswers.over] that loader because it looks an asset up again where a load cannot be abandoned.
 */
internal fun javaFxAudioEngine(
    classLoader: ClassLoader?,
    assetDirectories: List<String>,
    videoEngine: ((ClassLoader, Long) -> VideoPlaybackEngine)? = null,
): PlaybackEngine {
    val answers = AssetAnswers()
    return answeredJavaFxAudioEngine(
        classLoader = classLoader,
        assetDirectories = assetDirectories,
        answers = answers,
        videoEngine = videoEngine ?: { loader: ClassLoader, readyTimeoutMs: Long ->
            createJavaFxVideoEngine(answers.over(loader), readyTimeoutMs)
        },
    )
}

/** [javaFxAudioEngine] with the record of the bridge's asset answers in the caller's hands. */
internal fun answeredJavaFxAudioEngine(
    classLoader: ClassLoader?,
    assetDirectories: List<String>,
    answers: AssetAnswers,
    videoEngine: (ClassLoader, Long) -> VideoPlaybackEngine,
): PlaybackEngine {
    val loader: ClassLoader = resolveClassLoader(classLoader)
    return videoBackedPlaybackEngine(
        video = videoEngine(loader, ENGINE_READY_TIMEOUT_MS),
        classLoader = loader,
        assetDirectories = assetDirectories.toList(),
        supportedSpeedRange = JAVAFX_SPEED_RANGE,
        onAssetResolved = answers::record,
        mapFailure = ::mapJavaFxFailure,
    )
}

internal fun resolveClassLoader(explicit: ClassLoader?): ClassLoader =
    explicit
        ?: Thread.currentThread().contextClassLoader
        ?: JavaFxAudioPlayerException::class.java.classLoader

/** The package root of every video-player type; none of them may reach a consumer, not even through a cause. */
private const val VIDEO_PACKAGE_ROOT: String = "io.github.jamal_wia.kmptoolkit.video"

/**
 * Depth at which [withoutVideoTypes] stops rebuilding the cause chain; below it the chain is only checked for a video
 * type (see [withoutVideoTypes]).
 */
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
 * A chain longer than [MAX_CAUSE_DEPTH] or one that loops back to a throwable already visited is no longer rebuilt
 * there: the link at the cut is kept as it is when nothing below it is a video type, and replaced by a plain exception
 * without a cause when something is, so a video type never survives the cut. That check follows the rest of the chain
 * by identity, to its end or to the first throwable it has already seen, like `Throwable.printStackTrace`; a throwable
 * whose cause chain never ends (a `cause` that builds a new throwable on every read) is outside this contract, as it
 * is for the JDK's own printing.
 */
internal fun withoutVideoTypes(failure: Throwable): Throwable =
    clean(failure, Collections.newSetFromMap(IdentityHashMap()), 0)

private fun clean(failure: Throwable, visited: MutableSet<Throwable>, depth: Int): Throwable {
    if (depth >= MAX_CAUSE_DEPTH || !visited.add(failure)) {
        // The cut: nothing below this link is followed, so a link that still reaches a video type is replaced here.
        return if (reachesVideoType(failure)) plainCopy(failure, null, describe(failure)) else failure
    }
    val cause: Throwable? = failure.cause
    val isVideo: Boolean = failure.isVideoType()
    val cleanCause: Throwable? = cause?.let { clean(it, visited, depth + 1) }
    return when {
        isVideo -> plainCopy(failure, cleanCause)
        cleanCause === cause -> failure
        // A non-video throwable over a video cause cannot have its cause replaced; wrap it in a plain one.
        else -> plainCopy(failure, cleanCause, describe(failure))
    }
}

private fun Throwable.isVideoType(): Boolean = javaClass.name.startsWith(VIDEO_PACKAGE_ROOT)

/**
 * Whether [start] or anything in its cause chain is a video type; the identity set makes a cyclic chain terminate.
 * Bounded by identity only, like `Throwable.printStackTrace`.
 */
private fun reachesVideoType(start: Throwable): Boolean {
    val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
    var current: Throwable? = start
    while (current != null && seen.add(current)) {
        if (current.isVideoType()) return true
        current = current.cause
    }
    return false
}

private fun describe(failure: Throwable): String = "${failure.javaClass.name}: ${failure.message}"

private fun plainCopy(source: Throwable, cause: Throwable?, message: String? = source.message): Throwable {
    val copy = IllegalStateException(message ?: source.javaClass.simpleName, cause)
    copy.stackTrace = source.stackTrace
    return copy
}
