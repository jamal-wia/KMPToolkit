@file:OptIn(ToolkitInternalApi::class, ToolkitInheritanceApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Creates a live player over [engine]: the queue, the state machine and the underrun accounting that every platform
 * shares. For the platform factories and for test doubles.
 *
 * @param coroutineContext where [LiveAudioPlayer.drain] waits for the engine.
 * @since 8.0.0
 */
@ToolkitInternalApi
public fun createLiveAudioPlayer(
    engine: LiveOutputEngine,
    config: LivePlaybackConfig,
    coroutineContext: CoroutineContext = Dispatchers.Default,
): LiveAudioPlayer = DefaultLiveAudioPlayer(engine, config, coroutineContext)

/**
 * A queued stretch of interleaved samples and how far playback is into it. [remaining] are the frames of it still
 * counted as buffered: whoever takes frames off it, to play or to drop them, takes them off that count too.
 */
private class Block(val samples: FloatArray, val epoch: Int, frames: Int, var offset: Int = 0) {
    val remaining: MutableStateFlow<Int> = MutableStateFlow(frames)
}

private const val EVENT_BUFFER: Int = 64

/**
 * Control calls run under one lock. `write` and the render callback take no lock, so neither can wait for a platform
 * call a control call is in. Every frame is subtracted from [queued] exactly once, by whoever takes it off
 * [Block.remaining].
 */
internal class DefaultLiveAudioPlayer(
    private val engine: LiveOutputEngine,
    private val config: LivePlaybackConfig,
    private val coroutineContext: CoroutineContext,
    /** Test seam: called by `write` with frames reserved, before (`false`) and after (`true`) they are queued. */
    private val onWriteStage: (sent: Boolean) -> Unit = {},
) : LiveAudioPlayer, LiveRenderSource {
    private val channels: Int = config.format.channelCount
    private val capacity: Long = framesOf(config.bufferCapacity).coerceAtLeast(1)
    private val threshold: Long = framesOf(config.startThreshold).coerceAtMost(capacity)

    private val gate: StateMachineLock = StateMachineLock()
    private val mutableState: MutableStateFlow<LivePlaybackState> = MutableStateFlow(LivePlaybackState.Idle)
    private val queued: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val mutableEvents: MutableSharedFlow<LivePlaybackEvent> =
        MutableSharedFlow(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val queue: Channel<Block> = Channel(Channel.UNLIMITED)

    /** The partly played block; taken (set to null) by whoever works on it. */
    private val current: MutableStateFlow<Block?> = MutableStateFlow(null)

    /** Raised by every flush; blocks of an earlier epoch are dropped unplayed. */
    private val epoch: MutableStateFlow<Int> = MutableStateFlow(0)

    /** Frames taken for playback since the player was created: the position of events. */
    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)

    private var opened: Boolean = false

    override val state: StateFlow<LivePlaybackState> = mutableState.asStateFlow()
    override val bufferedFrames: StateFlow<Long> = queued.asStateFlow()
    override val events: Flow<LivePlaybackEvent> = mutableEvents.asSharedFlow()

    override fun start(): LiveResult<Unit> = gate.exclusive {
        when (val now: LivePlaybackState = mutableState.value) {
            LivePlaybackState.Buffering, LivePlaybackState.Playing -> SUCCESS
            LivePlaybackState.Idle, LivePlaybackState.Ended -> startOutput(now)
            else -> refused(now)
        }
    }

    private fun startOutput(from: LivePlaybackState): LiveResult<Unit> {
        if (!opened) {
            val asked: LiveResult<Unit> = engine.setOtherApps(config.otherApps)
            if (asked is LiveResult.Failure) return asked
            val output: LiveResult<Unit> = engine.setBuiltInOutput(config.builtInOutput)
            if (output is LiveResult.Failure) return output
            val open: LiveResult<Unit> = engine.open(config.format, config.usage, config.volume)
            if (open is LiveResult.Failure) return open
            engine.setRenderSource(this)
            opened = true
        }
        mutableState.value = LivePlaybackState.Buffering
        val started: LiveResult<Unit> = engine.start()
        if (started is LiveResult.Failure) {
            mutableState.compareAndSet(LivePlaybackState.Buffering, from)
            return started
        }
        promote()
        return SUCCESS
    }

    override fun write(samples: FloatArray, offset: Int, length: Int): LiveResult<Int> {
        requireRange(samples.size, offset, length)
        return enqueue(length / channels) { frames -> samples.copyOfRange(offset, offset + frames * channels) }
            .inUnits(channels)
    }

    override fun write(samples: ShortArray, offset: Int, length: Int): LiveResult<Int> {
        requireRange(samples.size, offset, length)
        return enqueue(length / channels) { frames ->
            FloatArray(frames * channels) { samples[offset + it] / PCM16_SCALE }
        }.inUnits(channels)
    }

    override fun writePcm16(bytes: ByteArray, offset: Int, length: Int): LiveResult<Int> {
        val bytesPerFrame: Int = channels * 2
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "range offset=$offset length=$length does not fit size ${bytes.size}"
        }
        require(length % bytesPerFrame == 0) { "length must be whole frames, was $length bytes" }
        return enqueue(length / bytesPerFrame) { frames ->
            FloatArray(frames * channels) { index ->
                val at: Int = offset + index * 2
                ((bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() shl 8)).toShort() / PCM16_SCALE
            }
        }.inUnits(bytesPerFrame)
    }

    /** A count of frames as a count of the caller's array elements, so that it adds up to an offset. */
    private fun LiveResult<Int>.inUnits(perFrame: Int): LiveResult<Int> = when (this) {
        is LiveResult.Success -> LiveResult.Success(value * perFrame)
        is LiveResult.Failure -> this
    }

    // No gate: a writer may be a platform audio thread, and a control call holds the gate across platform calls.
    private fun enqueue(wantedFrames: Int, copy: (frames: Int) -> FloatArray): LiveResult<Int> {
        val now: LivePlaybackState = mutableState.value
        if (now is LivePlaybackState.Released || now is LivePlaybackState.Failed || now == LivePlaybackState.Draining) {
            return refused(now)
        }
        // Read before reserving: a flush from here on either takes the block off the queue or is seen below.
        val before: Int = epoch.value
        val wanted: Long = wantedFrames.toLong()
        var accepted: Long
        while (true) {
            val buffered: Long = queued.value
            accepted = minOf(wanted, capacity - buffered).coerceAtLeast(0)
            if (accepted == 0L) return LiveResult.Success(0)
            if (queued.compareAndSet(buffered, buffered + accepted)) break
        }
        val block = Block(copy(accepted.toInt()), before, accepted.toInt())
        onWriteStage(false)
        queue.trySend(block)
        onWriteStage(true)
        if (epoch.value != before) discard(block)
        promote()
        return LiveResult.Success(accepted.toInt())
    }

    override suspend fun writeAll(samples: FloatArray, offset: Int, length: Int): LiveResult<Unit> {
        requireRange(samples.size, offset, length)
        return writeEverything(offset, length) { from, left -> write(samples, from, left) }
    }

    override suspend fun writeAll(samples: ShortArray, offset: Int, length: Int): LiveResult<Unit> {
        requireRange(samples.size, offset, length)
        return writeEverything(offset, length) { from, left -> write(samples, from, left) }
    }

    override suspend fun writeAllPcm16(bytes: ByteArray, offset: Int, length: Int): LiveResult<Unit> =
        writeEverything(offset, length) { from, left -> writePcm16(bytes, from, left) }

    private suspend fun writeEverything(
        offset: Int,
        length: Int,
        write: (from: Int, left: Int) -> LiveResult<Int>,
    ): LiveResult<Unit> {
        var from: Int = offset
        var left: Int = length
        while (true) {
            when (val written: LiveResult<Int> = write(from, left)) {
                is LiveResult.Failure -> return written
                is LiveResult.Success -> {
                    from += written.value
                    left -= written.value
                }
            }
            if (left == 0) return SUCCESS
            combine(queued, mutableState) { waiting, now ->
                waiting < capacity || now is LivePlaybackState.Released || now is LivePlaybackState.Failed ||
                    now == LivePlaybackState.Draining
            }.first { it }
        }
    }

    override fun pause(): LiveResult<Unit> = gate.exclusive {
        when (val now: LivePlaybackState = mutableState.value) {
            LivePlaybackState.Paused -> SUCCESS
            LivePlaybackState.Buffering, LivePlaybackState.Playing -> {
                val paused: LiveResult<Unit> = engine.pause()
                if (paused is LiveResult.Success) mutableState.value = LivePlaybackState.Paused
                paused
            }

            else -> refused(now)
        }
    }

    override fun resume(): LiveResult<Unit> = gate.exclusive {
        when (val now: LivePlaybackState = mutableState.value) {
            LivePlaybackState.Buffering, LivePlaybackState.Playing -> SUCCESS
            LivePlaybackState.Paused -> startOutput(now)
            else -> refused(now)
        }
    }

    override fun flush(): LiveResult<Unit> = gate.exclusive {
        val now: LivePlaybackState = mutableState.value
        if (now is LivePlaybackState.Released || now is LivePlaybackState.Failed) {
            refused(now)
        } else {
            dropQueued()
            if (opened) engine.flush()
            if (config.underrun == UnderrunPolicy.PAUSE_UNTIL_THRESHOLD) {
                mutableState.compareAndSet(LivePlaybackState.Playing, LivePlaybackState.Buffering)
            }
            SUCCESS
        }
    }

    override suspend fun drain(): LiveResult<Unit> {
        val refusal: LiveResult<Unit>? = gate.exclusive {
            when (val now: LivePlaybackState = mutableState.value) {
                LivePlaybackState.Buffering, LivePlaybackState.Playing, LivePlaybackState.Draining -> {
                    mutableState.value = LivePlaybackState.Draining
                    null
                }

                LivePlaybackState.Ended -> SUCCESS
                else -> refused(now)
            }
        }
        if (refusal != null) return refusal
        try {
            combine(queued, mutableState) { waiting, now -> waiting == 0L || now != LivePlaybackState.Draining }
                .first { it }
            if (mutableState.value == LivePlaybackState.Draining) {
                withContext(coroutineContext) { drainOutput() }
            }
        } catch (cancellation: CancellationException) {
            mutableState.compareAndSet(LivePlaybackState.Draining, LivePlaybackState.Playing)
            throw cancellation
        }
        return gate.exclusive {
            when (val now: LivePlaybackState = mutableState.value) {
                LivePlaybackState.Draining -> {
                    engine.pause()
                    mutableState.value = LivePlaybackState.Ended
                    SUCCESS
                }

                LivePlaybackState.Ended -> SUCCESS
                else -> refused(now)
            }
        }
    }

    /** The platform may hold its drain forever once something else paused the output: end it with the state. */
    private suspend fun drainOutput(): Unit = coroutineScope {
        val output: Job = launch { engine.drain() }
        val watcher: Job = launch {
            mutableState.first { it != LivePlaybackState.Draining }
            output.cancel()
        }
        output.join()
        watcher.cancel()
    }

    override fun release() {
        gate.exclusive {
            if (mutableState.getAndUpdate { LivePlaybackState.Released } != LivePlaybackState.Released) {
                val _ = runCatching { engine.close() }
                dropQueued()
            }
        }
    }

    override fun render(destination: FloatArray, offset: Int, frames: Int): Int {
        promote()
        val now: LivePlaybackState = mutableState.value
        var copied = 0
        if (now == LivePlaybackState.Playing || now == LivePlaybackState.Draining) {
            while (copied < frames) {
                val block: Block = current.getAndUpdate { null } ?: queue.tryReceive().getOrNull() ?: break
                if (block.epoch != epoch.value) {
                    discard(block)
                    continue
                }
                val available: Int = block.remaining.value
                val step: Int = minOf(available, frames - copied)
                // Lost the frames to a flush in the meantime: they are not played and not counted here.
                if (step == 0 || !block.remaining.compareAndSet(available, available - step)) continue
                block.samples.copyInto(
                    destination,
                    offset + copied * channels,
                    block.offset,
                    block.offset + step * channels,
                )
                block.offset += step * channels
                copied += step
                played.update { it + step }
                queued.update { it - step }
                if (step < available) keep(block)
            }
        }
        destination.fill(0f, offset + copied * channels, offset + frames * channels)
        if (now == LivePlaybackState.Playing && copied < frames) {
            mutableEvents.tryEmit(LivePlaybackEvent.Underrun(played.value, (frames - copied).toLong()))
            if (config.underrun == UnderrunPolicy.PAUSE_UNTIL_THRESHOLD) {
                mutableState.compareAndSet(LivePlaybackState.Playing, LivePlaybackState.Buffering)
            }
        }
        return copied
    }

    override fun onRouteChanged(output: AudioOutputKind) {
        mutableEvents.tryEmit(LivePlaybackEvent.OutputChanged(played.value, output))
    }

    /** Another app or a call took the output: pause, and leave resuming to the app. */
    override fun onInterrupted() {
        // A drain() in progress ends with IllegalState(Paused): the tail must not play into the call.
        val wasRunning: Boolean =
            mutableState.compareAndSet(LivePlaybackState.Playing, LivePlaybackState.Paused) ||
                mutableState.compareAndSet(LivePlaybackState.Buffering, LivePlaybackState.Paused) ||
                mutableState.compareAndSet(LivePlaybackState.Draining, LivePlaybackState.Paused)
        if (wasRunning) mutableEvents.tryEmit(LivePlaybackEvent.Interrupted(played.value))
    }

    override fun onInterruptionEnded(shouldResume: Boolean) {
        if (mutableState.value == LivePlaybackState.Paused) {
            mutableEvents.tryEmit(LivePlaybackEvent.InterruptionEnded(played.value, resumed = false))
        }
    }

    override fun onFailed(error: LivePlaybackError) {
        mutableState.update {
            if (it is LivePlaybackState.Released || it is LivePlaybackState.Failed) {
                it
            } else {
                LivePlaybackState.Failed(error)
            }
        }
    }

    /** Puts the rest of a block back, unless a flush came while it was held. */
    private fun keep(block: Block) {
        current.value = block
        if (block.epoch != epoch.value && current.compareAndSet(block, null)) discard(block)
    }

    /** Takes what is left of [block] out of the count; harmless when someone else already did. */
    private fun discard(block: Block) {
        val left: Int = block.remaining.getAndUpdate { 0 }
        if (left > 0) queued.update { it - left }
    }

    private fun dropQueued() {
        epoch.update { it + 1 }
        current.getAndUpdate { null }?.let(::discard)
        while (true) {
            discard(queue.tryReceive().getOrNull() ?: break)
        }
    }

    /** Buffering becomes Playing once enough is queued. */
    private fun promote() {
        val waiting: Long = queued.value
        if (waiting >= threshold && waiting > 0) {
            mutableState.compareAndSet(LivePlaybackState.Buffering, LivePlaybackState.Playing)
        }
    }

    private fun refused(now: LivePlaybackState): LiveResult.Failure = LiveResult.Failure(
        when (now) {
            LivePlaybackState.Released -> LivePlaybackError.AlreadyReleased
            is LivePlaybackState.Failed -> now.error
            else -> LivePlaybackError.IllegalState(now)
        },
    )

    private fun requireRange(size: Int, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= size - length) {
            "range offset=$offset length=$length does not fit size $size"
        }
        require(length % channels == 0) { "length must be whole frames, was $length samples" }
    }

    private fun framesOf(duration: Duration): Long =
        if (duration.isInfinite()) {
            Int.MAX_VALUE.toLong()
        } else {
            duration.inWholeMilliseconds.coerceAtMost(Int.MAX_VALUE.toLong()) * config.format.sampleRate / 1000
        }

    private companion object {
        val SUCCESS: LiveResult<Unit> = LiveResult.Success(Unit)
        const val PCM16_SCALE: Float = 32_768f
    }
}
