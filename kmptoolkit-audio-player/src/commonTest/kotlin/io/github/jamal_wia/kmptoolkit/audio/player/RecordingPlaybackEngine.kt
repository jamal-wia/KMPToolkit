package io.github.jamal_wia.kmptoolkit.audio.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Minimal scriptable [PlaybackEngine] for the tests in this module.
 *
 * Intentionally *not* the published `FakePlaybackEngine` from `kmptoolkit-audio-player-testing`:
 * that module depends on this one, so depending on it from here would be a project cycle. This
 * double stays deliberately small — it records what the player asked for and lets a test drive the
 * playhead and the listener; anything a consumer would want from a fixture belongs in the published
 * one instead.
 */
internal class RecordingPlaybackEngine(
    var duration: Long = DEFAULT_DURATION_MS,
    override val supportedSpeedRange: ClosedFloatingPointRange<Float> = 0f..Float.POSITIVE_INFINITY,
) : PlaybackEngine {

    var listener: PlaybackEngineListener? = null
        private set

    var position: Long = 0L
    var loadFailure: Throwable? = null
    var loadDelayMs: Long = 0L

    /** Virtual time a cancelled load takes to unwind, like a platform handle that is slow to free. */
    var unwindDelayMs: Long = 0L

    /**
     * When non-`null`, a load that is cancelled throws this instead of the cancellation — the way an
     * engine whose platform reports "released while loading" as an ordinary error behaves.
     */
    var failureWhenCancelled: Throwable? = null

    /** Runs as the load finishes successfully, like a platform error arriving right after "prepared". */
    var afterLoad: (() -> Unit)? = null

    /** Loads currently running, and the most that ever ran at once — the player promises one. */
    var activeLoads: Int = 0
        private set
    var maxConcurrentLoads: Int = 0
        private set

    /** Times [release] ran while a load was still running on the engine; the player promises zero. */
    var releasesDuringLoad: Int = 0
        private set

    /** When non-`null`, [positionMs] throws it (after counting the read in [positionReads]). */
    var positionFailure: Throwable? = null
    var positionReads: Int = 0
        private set

    /** When non-`null`, [durationMs] throws it. */
    var durationFailure: Throwable? = null

    /** When non-`null`, [release] throws it after doing its work: a platform that cannot free its handle. */
    var releaseFailure: Throwable? = null

    /** When non-`null`, [dispose] throws it after doing its work. */
    var disposeFailure: Throwable? = null

    /** How many times [dispose] ran; the player promises exactly one, from `release()`. */
    var disposeCount: Int = 0
        private set

    /** The order of [release] and [dispose] calls, to prove "dispose runs last". */
    val freeLog: MutableList<String> = mutableListOf()

    /** When non-`null`, [setSpeed], [setVolume] and [setLooping] throw it (after recording the call). */
    var settingFailure: Throwable? = null

    val loadedSources: MutableList<AudioSource> = mutableListOf()
    val seekTargets: MutableList<Long> = mutableListOf()
    var started: Int = 0
    var paused: Int = 0
    var appliedSpeed: Float = 1.0f

    /** The last effective volume pushed by the player (`0f` while muted); `1f` until the first push. */
    var appliedVolume: Float = 1.0f

    /** Every volume the player pushed, in order — "not pushed while idle" is an assertion about this list. */
    val volumePushes: MutableList<Float> = mutableListOf()

    /** The last looping flag pushed by the player. */
    var appliedLooping: Boolean = false
    var releaseCount: Int = 0

    override fun setListener(listener: PlaybackEngineListener?) {
        this.listener = listener
    }

    override suspend fun load(source: AudioSource) {
        loadedSources += source
        activeLoads++
        maxConcurrentLoads = maxOf(maxConcurrentLoads, activeLoads)
        try {
            if (loadDelayMs > 0L) {
                try {
                    delay(loadDelayMs)
                } catch (cancellation: CancellationException) {
                    throw failureWhenCancelled ?: cancellation
                }
            }
            loadFailure?.let { failure: Throwable -> throw failure }
            position = 0L
            afterLoad?.invoke()
        } finally {
            if (unwindDelayMs > 0L) withContext(NonCancellable) { delay(unwindDelayMs) }
            activeLoads--
        }
    }

    override fun start() {
        started++
    }

    override fun pause() {
        paused++
    }

    override fun seekTo(positionMs: Long) {
        seekTargets += positionMs
        position = positionMs
    }

    override fun setSpeed(speed: Float) {
        appliedSpeed = speed
        settingFailure?.let { failure: Throwable -> throw failure }
    }

    override fun setVolume(volume: Float) {
        appliedVolume = volume
        volumePushes += volume
        settingFailure?.let { failure: Throwable -> throw failure }
    }

    override fun setLooping(looping: Boolean) {
        appliedLooping = looping
        settingFailure?.let { failure: Throwable -> throw failure }
    }

    /** Reports a stall (`true`) or its end (`false`) to the player, as a platform would. */
    fun setBuffering(isBuffering: Boolean) {
        listener?.onBufferingChanged(isBuffering)
    }

    override fun durationMs(): Long {
        durationFailure?.let { failure: Throwable -> throw failure }
        return duration
    }

    override fun positionMs(): Long {
        positionReads++
        positionFailure?.let { failure: Throwable -> throw failure }
        return position
    }

    override fun dispose() {
        disposeCount++
        freeLog += "dispose"
        disposeFailure?.let { failure: Throwable -> throw failure }
    }

    override fun release() {
        freeLog += "release"
        releaseCount++
        if (activeLoads > 0) releasesDuringLoad++
        position = 0L
        releaseFailure?.let { failure: Throwable -> throw failure }
    }

    private companion object {
        const val DEFAULT_DURATION_MS: Long = 10_000L
    }
}
