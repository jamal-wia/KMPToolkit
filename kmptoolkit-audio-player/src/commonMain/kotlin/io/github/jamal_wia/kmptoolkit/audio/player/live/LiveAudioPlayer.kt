package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Plays PCM the app pushes (a network stream, synthesis, a recorder's stream). Independent of the player of files and
 * URLs.
 *
 * Implementing it needs an opt-in, because members may be added in a minor release; in tests use the
 * `FakeLiveAudioPlayer` of `kmptoolkit-audio-player-testing` once it ships.
 *
 * @since 8.0.0
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface LiveAudioPlayer {
    public val state: StateFlow<LivePlaybackState>

    /** Frames queued and not yet taken for playback. */
    public val bufferedFrames: StateFlow<Long>

    /** What happens to the playback, in order, with frame positions. */
    public val events: Flow<LivePlaybackEvent>

    /** Starts the output: [LivePlaybackState.Buffering] until the start threshold is queued, then Playing. */
    public fun start(): LiveResult<Unit>

    /**
     * Queues up to [length] interleaved samples from [offset]. Never blocks.
     *
     * @return the number of frames accepted.
     */
    public fun write(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): LiveResult<Int>

    /** As the other [write], for 16-bit samples. */
    public fun write(samples: ShortArray, offset: Int = 0, length: Int = samples.size - offset): LiveResult<Int>

    /** Suspends until all of the samples are queued. */
    public suspend fun writeAll(
        samples: FloatArray,
        offset: Int = 0,
        length: Int = samples.size - offset,
    ): LiveResult<Unit>

    public fun pause(): LiveResult<Unit>

    public fun resume(): LiveResult<Unit>

    /** Drops the queued audio. */
    public fun flush(): LiveResult<Unit>

    /** Plays what is queued, then [LivePlaybackState.Ended]. */
    public suspend fun drain(): LiveResult<Unit>

    /** Idempotent, never throws. */
    public fun release()
}
