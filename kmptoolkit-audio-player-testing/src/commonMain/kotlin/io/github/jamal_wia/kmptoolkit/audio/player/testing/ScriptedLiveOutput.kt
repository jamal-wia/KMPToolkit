@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioFormat
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveOutputEngine
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackError
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackUsage
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveRenderSource
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveResult
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import kotlinx.coroutines.CompletableDeferred

/**
 * A live output driven by the test: nothing is played until [pull] asks the player for frames.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public class ScriptedLiveOutput : LiveOutputEngine {
    private var source: LiveRenderSource? = null
    private var channelCount: Int = 1
    private var running: Boolean = false

    /** The format of the last [open], `null` before it. */
    public var format: LiveAudioFormat? = null
        private set

    /** When set, the next [open] fails with it. */
    public var openFailure: LivePlaybackError? = null

    public var startCount: Int = 0
        private set
    public var pauseCount: Int = 0
        private set
    public var flushCount: Int = 0
        private set
    public var closeCount: Int = 0
        private set

    /** When set, [drain] suspends until it is completed. */
    public var drainGate: CompletableDeferred<Unit>? = null

    // As Android: every audio focus is taken. Nothing about it can refuse.
    override fun setOtherApps(otherApps: OtherAppsAudio?): LiveResult<Unit> = LiveResult.Success(Unit)

    override fun setBuiltInOutput(output: BuiltInOutput): LiveResult<Unit> = LiveResult.Success(Unit)

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        openFailure?.let {
            openFailure = null
            return LiveResult.Failure(it)
        }
        this.format = format
        channelCount = format.channelCount
        return LiveResult.Success(Unit)
    }

    override fun setRenderSource(source: LiveRenderSource) {
        this.source = source
    }

    override fun start(): LiveResult<Unit> {
        startCount++
        running = true
        return LiveResult.Success(Unit)
    }

    override fun pause(): LiveResult<Unit> {
        pauseCount++
        running = false
        return LiveResult.Success(Unit)
    }

    override fun flush() {
        flushCount++
    }

    override suspend fun drain() {
        drainGate?.await()
    }

    override fun close() {
        closeCount++
        running = false
        source = null
    }

    /**
     * Asks for [frames] frames, as the audio callback would; silence where nothing is queued. Like a platform output
     * it asks only while started: before [start], after [pause] and after an interruption the result is silence and
     * the player is not asked.
     */
    public fun pull(frames: Int): FloatArray {
        val buffer = FloatArray(frames * channelCount)
        if (running) source?.render(buffer, 0, frames)
        return buffer
    }

    public fun simulateRouteChange(output: AudioOutputKind) {
        source?.onRouteChanged(output)
    }

    public fun simulateInterruption() {
        running = false
        source?.onInterrupted()
    }

    public fun simulateInterruptionEnd(shouldResume: Boolean) {
        source?.onInterruptionEnded(shouldResume)
    }

    public fun simulateFailure(error: LivePlaybackError) {
        source?.onFailed(error)
    }
}
