package io.github.jamal_wia.kmptoolkit.core

/**
 * What an AVPlayer engine of the suite tells an [EndOfPlaybackArbiter] about one loaded source, and what it does for
 * it. [S] is the engine's identity of one seek. Main thread only.
 */
@ToolkitInternalApi
public interface EndOfPlaybackPort<S : Any> {
    /** The length of the source; `0` when unknown. */
    public val durationMs: Long

    /** Where the item's clock stands. */
    public val clockMs: Long

    /** The target of the latest seek accepted and not completed yet (on any thread), or `null`. */
    public val pendingTargetMs: Long?

    /** Whether the app last asked to play. */
    public val wantsToPlay: Boolean

    /** Whether the source is to restart at its end. */
    public val isLooping: Boolean

    /** Whether [seek] is the latest seek accepted and has not completed. */
    public fun isPending(seek: S): Boolean

    /** The target of [seek]. */
    public fun targetMsOf(seek: S): Long

    /** Begins a seek of the engine's own to the start, hands it to the player and returns it. */
    public fun seekToStart(): S

    /** Plays again if the app last asked to play, behind the calls already queued for the main thread. */
    public fun resumeIfPlaying()

    /** Runs [block] behind the calls already queued for the main thread, only while the source is still loaded. */
    public fun runBehindQueued(block: () -> Unit)

    /** Brings the engine's cached readings up to date before a completion is reported. */
    public fun refresh()

    /** Tells the listener that the source completed. */
    public fun reportCompletion()
}

/**
 * The one rule both AVPlayer engines of the suite apply to the end of a source, its seeks and its looping restart. One
 * instance per loaded source, main thread only.
 *
 * AVPlayer pauses at its end and posts the end on the main queue, possibly after a later seek (or two) has completed,
 * and it does not post it again. A completion describes the playhead when it was reported, so an end that a seek away
 * from the end has superseded is neither reported nor restarted, and a source the app was playing goes on from the
 * seek's target.
 */
@ToolkitInternalApi
public class EndOfPlaybackArbiter<S : Any>(private val port: EndOfPlaybackPort<S>) {
    /** The seek of the latest looping restart, which is the engine's own and supersedes no end. */
    private var restartSeek: S? = null

    /** The latest seek of the app applied since the last start or looping restart. */
    private var lastAppSeek: S? = null

    /** Whether any seek of the app applied since then went onto or past the end of a source of known length. */
    private var seekedOntoEnd: Boolean = false

    /** Whether a seek moved away from an end already reached, whose report AVFoundation may still owe. */
    private var supersededEnd: Boolean = false

    /** Whether the end reached since the last start has been reported: it is owed no more. */
    private var endReported: Boolean = false

    /** Applies the app's [seek]; [apply] hands it to the player. */
    public fun seek(seek: S, apply: () -> Unit) {
        val targetMs: Long = port.targetMsOf(seek)
        lastAppSeek = seek
        val leavesReachedEnd: Boolean = !endReported && !isAtOrPastEnd(targetMs) && isClockAtEnd()
        // Only raised here: a second seek finds the clock off the end and the report of that end is still owed.
        if (leavesReachedEnd) supersededEnd = true
        if (isAtOrPastEnd(targetMs)) seekedOntoEnd = true
        apply()
        // AVPlayer pauses at its end, and the report that would set it playing again may come late or not at all.
        if (leavesReachedEnd) port.resumeIfPlaying()
    }

    /**
     * For a start the app asked for. `true` when it has been served by a looping restart: the latest seek of the app
     * rests on the end of a looping source, whose report AVPlayer may have posted already and does not post again.
     * Otherwise the caller plays.
     */
    public fun start(): Boolean {
        if (port.isLooping && restsAtEnd()) {
            restartFromZero()
            return true
        }
        forget()
        endReported = false
        return false
    }

    /**
     * AVFoundation reported the end. A looping source restarts, otherwise the source completes, unless a seek away
     * from the end has superseded this end. A seek to or past the end supersedes nothing, so its end is a real one;
     * on a looping source the restart comes after that seek and only if the app is playing then. AVFoundation can post
     * the end of a seek onto the end after that seek, and even a later one away from the end, has completed: a paused
     * source stays where the app's latest seek put it then too.
     */
    public fun playedToEnd() {
        // A playhead that is back at the end by now has reached it again, and that end is a real one.
        if (supersededEnd) {
            supersededEnd = false
            if (port.pendingTargetMs == null && !isClockAtEnd()) {
                port.resumeIfPlaying()
                return
            }
        }
        val pendingTarget: Long? = port.pendingTargetMs
        val ownRestart: Boolean = restartSeek?.let(port::isPending) == true
        if (pendingTarget != null && !ownRestart && pendingTarget < port.durationMs) {
            port.resumeIfPlaying()
            return
        }
        if (!port.isLooping) {
            port.refresh()
            endReported = true
            port.reportCompletion()
        } else if (pendingTarget == null || ownRestart) {
            // A paused source reaches no end by itself, so after a seek onto the end this one is AVFoundation's late
            // report of that seek. The app's seeks are the later calls: the playhead stays; start() takes it from there.
            val lateEndOfASeek: Boolean = !port.wantsToPlay && !ownRestart && seekedOntoEnd
            if (!lateEndOfASeek) restartFromZero()
        } else {
            // A seek to or past the end is accepted and not applied yet: restarting here would put the restart's
            // playhead over the accepted one, and the seek queued behind would move the player back to the end.
            // Queued behind it instead, so the calls take effect in the order they were made.
            port.runBehindQueued {
                val later: Long? = port.pendingTargetMs
                val movedAway: Boolean = later != null && later < port.durationMs
                if (port.wantsToPlay && !movedAway) restartFromZero()
            }
        }
    }

    /** Whether the latest seek of the app went onto or past the end, and no other seek has been accepted since. */
    private fun restsAtEnd(): Boolean {
        val seek: S = lastAppSeek ?: return false
        val isLatest: Boolean = port.pendingTargetMs == null || port.isPending(seek)
        return isLatest && isAtOrPastEnd(port.targetMsOf(seek))
    }

    private fun isAtOrPastEnd(positionMs: Long): Boolean {
        val durationMs: Long = port.durationMs
        return durationMs > 0L && positionMs >= durationMs
    }

    private fun isClockAtEnd(): Boolean {
        val durationMs: Long = port.durationMs
        return durationMs > 0L && port.clockMs >= durationMs - END_TOLERANCE_MS
    }

    private fun restartFromZero() {
        forget()
        restartSeek = port.seekToStart()
        // Only a source the app is playing restarts: a pause that ran before the end stays a pause.
        port.resumeIfPlaying()
    }

    private fun forget() {
        lastAppSeek = null
        seekedOntoEnd = false
        supersededEnd = false
    }

    private companion object {
        /** How short of the duration the item's clock may stand and still be at the end. */
        const val END_TOLERANCE_MS: Long = 10L
    }
}
