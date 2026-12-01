@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.bridge.videoBackedPlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.createVlcjVideoEngine
import java.util.Collections
import java.util.IdentityHashMap

/** The rate range of libVLC 3 (`INPUT_RATE_MIN`/`INPUT_RATE_MAX` of `vlc_input.h`: 1/32 to 32). */
internal val VLC_SPEED_RANGE: ClosedFloatingPointRange<Float> = 0.03125f..32f

/**
 * Builds the engine of [createVlcjAudioPlayer]. [videoEngine] is the seam of the tests: they see the libVLC arguments and
 * the class loader the engine is built with.
 */
internal fun vlcjAudioEngine(
    vlcArgs: List<String>,
    classLoader: ClassLoader?,
    assetDirectories: List<String>,
    videoEngine: (List<String>, ClassLoader) -> VideoPlaybackEngine = ::createVlcjVideoEngine,
): PlaybackEngine {
    val loader: ClassLoader = resolveClassLoader(classLoader)
    return videoBackedPlaybackEngine(
        video = videoEngine(vlcArgs.toList(), loader),
        classLoader = loader,
        assetDirectories = assetDirectories.toList(),
        supportedSpeedRange = VLC_SPEED_RANGE,
        mapFailure = ::mapVlcFailure,
    )
}

internal fun resolveClassLoader(explicit: ClassLoader?): ClassLoader =
    explicit
        ?: Thread.currentThread().contextClassLoader
        ?: VlcAudioPlayerException::class.java.classLoader

/** The package root of every video-player type; none of them may reach a consumer, not even through a cause. */
private const val VIDEO_PACKAGE_ROOT: String = "io.github.jamal_wia.kmptoolkit.video"

/**
 * Depth at which [withoutVideoTypes] stops rebuilding the cause chain; below it the chain is only checked for a video
 * type (see [withoutVideoTypes]).
 */
private const val MAX_CAUSE_DEPTH: Int = 16

/**
 * Maps what the VLCJ video engine throws to the audio side's types, so no video type reaches a consumer, neither as the
 * error nor anywhere in its cause chain. Anything not listed (`FileNotFoundException`, `IllegalArgumentException`, ...)
 * passes unchanged unless it is itself a video type, which becomes a plain exception (see [withoutVideoTypes]).
 */
internal fun mapVlcFailure(failure: Throwable): Throwable = when (failure) {
    is VlcUnavailableException ->
        VlcAudioPlayerException.Unavailable(
            failure.message ?: "libvlc is not available",
            failure.cause?.let(::withoutVideoTypes),
        )
    is VlcPlaybackException -> VlcAudioPlayerException.Playback(failure.message ?: "VLC could not play the source")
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
