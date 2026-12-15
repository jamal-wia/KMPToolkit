package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode

/**
 * The platform output of a live player. The engine pulls: its audio callback asks the [LiveRenderSource] for frames.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface LiveOutputEngine {
    /**
     * What the next [open] and [start] ask of other apps' audio; null follows the usage. A platform without the choice
     * leaves this as it is: only null is taken.
     */
    public fun setOtherApps(otherApps: OtherAppsAudio?): LiveResult<Unit> =
        if (otherApps == null) {
            LiveResult.Success(Unit)
        } else {
            LiveResult.Failure(
                LivePlaybackError.UnsupportedOtherApps(otherApps, Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            )
        }

    /**
     * Where a voice-communication output is heard on the device itself. A platform without the choice leaves this as
     * it is: only the loudspeaker is taken. What depends on the usage is refused by [open].
     */
    public fun setBuiltInOutput(output: BuiltInOutput): LiveResult<Unit> =
        if (output == BuiltInOutput.LOUDSPEAKER) {
            LiveResult.Success(Unit)
        } else {
            LiveResult.Failure(
                LivePlaybackError.UnsupportedOutput(output, Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            )
        }

    /** Opens the output. */
    public fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit>

    /** Sets where frames come from and where the engine reports; call before [start]. */
    public fun setRenderSource(source: LiveRenderSource)

    /** Starts, or continues after [pause]. */
    public fun start(): LiveResult<Unit>

    public fun pause(): LiveResult<Unit>

    /** Drops what the engine has pulled and not yet played. */
    public fun flush()

    /** Suspends until every frame pulled so far has been played. */
    public suspend fun drain()

    /** Idempotent, never throws. Nothing is pulled or reported after it returns. */
    public fun close()
}

/**
 * The player's side of a [LiveOutputEngine]. Called from platform threads; must not block.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface LiveRenderSource {
    /**
     * Fills [destination] from index [offset] with [frames] interleaved frames, silence where nothing is queued.
     *
     * @return how many of them came from the queue.
     */
    public fun render(destination: FloatArray, offset: Int, frames: Int): Int

    public fun onRouteChanged(output: AudioOutputKind)

    public fun onInterrupted()

    public fun onInterruptionEnded(shouldResume: Boolean)

    /** The output broke beyond use. */
    public fun onFailed(error: LivePlaybackError)
}
