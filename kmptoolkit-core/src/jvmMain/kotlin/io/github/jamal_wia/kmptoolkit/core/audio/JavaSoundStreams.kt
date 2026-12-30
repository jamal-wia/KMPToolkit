@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A line that returns nothing this many times in a row while running is treated as lost (about two seconds). */
internal const val MAX_EMPTY_TRANSFERS: Int = 200

private const val EMPTY_TRANSFER_BACKOFF_MILLIS: Long = 10L

internal val DesktopSampleFormat.bytes: Int
    get() = when (this) {
        DesktopSampleFormat.INT16 -> 2
        DesktopSampleFormat.INT24 -> 3
        DesktopSampleFormat.INT32, DesktopSampleFormat.FLOAT32 -> 4
    }

/**
 * The thread of one run of a stream, from start to stop. It waits for the run before it ([previous]) to end first: a
 * stream restarted from its own callback would otherwise have two threads on the same buffers.
 */
private class Pump(name: String, previous: Pump?, body: (Pump) -> Unit) {

    private val halt: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Dropped once it has ended, so restarts do not build up a chain. */
    private val earlier: MutableStateFlow<Pump?> = MutableStateFlow(previous)
    private val thread: Thread = Thread(
        {
            earlier.value?.join()
            earlier.value = null
            body(this)
        },
        name,
    ).apply { isDaemon = true }

    val halted: Boolean get() = halt.value

    private val transfers: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val inLine: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val stalled: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Set by the stream before the thread starts. */
    var watching: Job? = null

    /** How many calls of the line have moved something. */
    val progress: Long get() = transfers.value

    /** Whether the thread is inside the line now; a slow callback of the caller is not a stall. */
    val waitsForLine: Boolean get() = inLine.value

    fun stall() {
        stalled.value = true
    }

    /** One `read` or `write` of the line. @throws DesktopAudioException when the watch gave the line up. */
    fun move(call: () -> Int): Int {
        inLine.value = true
        val moved: Int = try {
            call()
        } finally {
            inLine.value = false
        }
        if (stalled.value && !halted) throw DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        if (moved > 0) transfers.update { it + 1 }
        return moved
    }

    fun start() {
        thread.start()
    }

    fun halt() {
        halt.value = true
        watching?.cancel()
    }

    /**
     * Waits for the thread to end, unless the caller is it or the thread it is itself waiting for. An interrupt is kept
     * for the caller, not obeyed.
     */
    fun await() {
        if (runsOrFollows(Thread.currentThread())) return
        join()
    }

    private fun runsOrFollows(caller: Thread): Boolean =
        generateSequence(this) { it.earlier.value }.any { it.thread === caller }

    private fun join() {
        var interrupted = false
        while (true) {
            try {
                thread.join()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/** Start, stop and close of a stream that moves sound on its own [Pump] thread. */
private abstract class PumpedStream(private val name: String, private val watch: DesktopStallWatch?) : DesktopStream {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by [lock].
    private var pump: Pump? = null
    private var running: Boolean = false
    private var closed: Boolean = false

    /** Makes the line move sound; called before the thread starts. */
    protected abstract fun startLine()

    protected abstract fun stopLine()

    protected abstract fun closeLine()

    protected abstract fun transfer(pump: Pump)

    protected abstract fun report(error: DesktopAudioException)

    override fun start() {
        // A previous run that was stopped from its own callback may still be on its way out.
        lock.exclusive { pump.takeIf { !running } }?.await()
        lock.exclusive {
            if (closed || running) return@exclusive
            try {
                startLine()
            } catch (error: Exception) {
                throw DesktopAudioException(DesktopAudioError.FAILED, error)
            }
            running = true
            pump = Pump(name, pump, ::run).also { next ->
                next.watching = watch?.let { watchStall(next, it) }
                next.start()
            }
        }
    }

    /** Stopping the line makes the blocked call return; the stream's own thread then reports the loss. */
    private fun watchStall(current: Pump, watch: DesktopStallWatch): Job =
        watch.watch(progress = { current.progress }, waiting = { current.waitsForLine }) {
            current.stall()
            lock.exclusive { if (pump === current && running) quietly { stopLine() } }
        }

    private fun run(current: Pump) {
        try {
            transfer(current)
        } catch (error: Exception) {
            if (!current.halted) {
                val failure: DesktopAudioException =
                    error as? DesktopAudioException ?: DesktopAudioException(DesktopAudioError.FAILED, error)
                // A dead run is no longer running, so start() tries again; before report(), which may call it.
                lock.submit {
                    if (pump === current && running) {
                        running = false
                        quietly { stopLine() }
                    }
                }
                report(failure)
            }
        } finally {
            current.watching?.cancel()
        }
    }

    override fun stop() {
        lock.exclusive { halt() }?.await()
    }

    override fun close() {
        val last: Pump? = lock.exclusive {
            val stopped: Pump? = halt()
            if (!closed) {
                closed = true
                quietly { closeLine() }
            }
            stopped
        }
        last?.await()
    }

    /** Lock held. Returns the latest run, so every stop and close waits for it. */
    private fun halt(): Pump? {
        val current: Pump? = pump
        if (running) {
            running = false
            current?.halt()
            quietly { stopLine() }
        }
        return current
    }

    private inline fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            // stop() and close() never throw: the device is gone or already released.
        }
    }
}

/** Counts transfers that moved nothing; a running line that keeps doing that is lost. */
private class EmptyTransfers {
    private var count: Int = 0

    fun note(moved: Int) {
        if (moved > 0) {
            count = 0
            return
        }
        count++
        if (count >= MAX_EMPTY_TRANSFERS) throw DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        Thread.sleep(EMPTY_TRANSFER_BACKOFF_MILLIS)
    }
}

internal class JavaSoundCaptureStream(
    line: CaptureLine,
    override val format: DesktopStreamFormat,
    framesPerBuffer: Int,
    sink: DesktopCaptureSink,
    watch: DesktopStallWatch? = null,
) : DesktopCaptureStream {

    private val stream = object : PumpedStream("kmptoolkit-capture", watch) {
        private val frameBytes: Int = format.channelCount * format.sampleFormat.bytes
        private val raw: ByteArray = ByteArray(framesPerBuffer * frameBytes)
        private val samples: FloatArray = FloatArray(framesPerBuffer * format.channelCount)
        override val format: DesktopStreamFormat get() = this@JavaSoundCaptureStream.format

        // Sound that arrived while stopped is stale, so it is dropped on the way back.
        override fun startLine() {
            line.flush()
            line.start()
        }

        override fun stopLine() = line.stop()

        override fun closeLine() = line.close()

        override fun report(error: DesktopAudioException) = sink.onError(error)

        override fun transfer(pump: Pump) {
            val empty = EmptyTransfers()
            val view: ByteBuffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            while (!pump.halted) {
                val read: Int = pump.move { line.read(raw, raw.size) }
                if (pump.halted) return
                val frames: Int = read / frameBytes
                empty.note(frames)
                if (frames == 0) continue
                decode(view, frames * format.channelCount)
                sink.onAudio(samples, frames, null, 0L)
            }
        }

        private fun decode(view: ByteBuffer, count: Int) {
            when (format.sampleFormat) {
                DesktopSampleFormat.INT16 -> for (i: Int in 0 until count) samples[i] = view.getShort(i * 2) / 32768f
                DesktopSampleFormat.INT24 -> for (i: Int in 0 until count) {
                    // Packed in three bytes; the top one carries the sign.
                    val low: Int = view.getShort(i * 3).toInt() and 0xFFFF
                    samples[i] = (low or (view.get(i * 3 + 2).toInt() shl 16)) / 8_388_608f
                }
                DesktopSampleFormat.INT32 -> for (i: Int in 0 until count) samples[i] = view.getInt(i * 4) / 2_147_483_648f
                DesktopSampleFormat.FLOAT32 -> for (i: Int in 0 until count) samples[i] = view.getFloat(i * 4)
            }
        }
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun close() = stream.close()
}

internal class JavaSoundRenderStream(
    private val line: RenderLine,
    override val format: DesktopStreamFormat,
    framesPerBuffer: Int,
    source: DesktopRenderSource,
    watch: DesktopStallWatch? = null,
) : DesktopRenderStream {

    /** Bumped by [flush]: a block read before it must not be played after it. */
    private val flushes: MutableStateFlow<Int> = MutableStateFlow(0)

    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)

    override val playedFrames: StateFlow<Long> = played.asStateFlow()

    private val stream = object : PumpedStream("kmptoolkit-render", watch) {
        private val frameBytes: Int = format.channelCount * format.sampleFormat.bytes
        private val raw: ByteArray = ByteArray(framesPerBuffer * frameBytes)
        private val samples: FloatArray = FloatArray(framesPerBuffer * format.channelCount)
        override val format: DesktopStreamFormat get() = this@JavaSoundRenderStream.format

        // The block still to be written, kept across stop and start. Touched only by the pump thread; thread start and
        // join order the runs.
        private var offset: Int = raw.size
        private var blockFlush: Int = 0

        // Frames of the source: asked for, and handed to the line (or discarded). The line's position is read against
        // the anchor, which moves at every flush, since a flushed line does not tell what it dropped. Pump thread only.
        private var pulled: Long = 0
        private var handed: Long = 0
        private var anchorFrames: Long = 0
        private var anchorPosition: Long = 0

        private fun discard() {
            handed = pulled
            anchorFrames = pulled
            anchorPosition = line.framePosition
            played.value = pulled
        }

        // A driver may report a frozen or zero position. A frame followed by a whole line buffer of others has left the
        // line for certain, so what was handed over bounds the position from below.
        private fun advance() {
            val reached: Long = maxOf(anchorFrames + (line.framePosition - anchorPosition), handed - line.bufferFrames)
            played.value = maxOf(played.value, minOf(reached, handed))
        }

        override fun startLine() = line.start()

        override fun stopLine() = line.stop()

        override fun closeLine() = line.close()

        override fun report(error: DesktopAudioException) = source.onError(error)

        override fun transfer(pump: Pump) {
            val empty = EmptyTransfers()
            val view: ByteBuffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            while (!pump.halted) {
                if (blockFlush != flushes.value) {
                    offset = raw.size
                    discard()
                }
                if (offset == raw.size) {
                    blockFlush = flushes.value
                    fill(view, framesPerBuffer)
                    pulled += framesPerBuffer
                    offset = 0
                    if (pump.halted) return
                    // Flushed while it was read: not to be played.
                    if (blockFlush != flushes.value) continue
                }
                val written: Int = pump.move { line.write(raw, offset, raw.size - offset) }
                offset += written
                handed += written / frameBytes
                // A flush that landed during the write ran before these bytes reached the line.
                if (blockFlush != flushes.value) {
                    flushLine()
                    offset = raw.size
                    discard()
                } else {
                    advance()
                }
                if (pump.halted) return
                empty.note(written)
            }
        }

        private fun fill(view: ByteBuffer, frames: Int) {
            val given: Int = source.read(samples, frames).coerceIn(0, frames)
            samples.fill(0f, given * format.channelCount, samples.size)
            when (format.sampleFormat) {
                DesktopSampleFormat.INT16 -> for (i: Int in samples.indices) {
                    view.putShort(i * 2, (samples[i] * 32768f).coerceIn(-32768f, 32767f).toInt().toShort())
                }
                DesktopSampleFormat.FLOAT32 -> for (i: Int in samples.indices) view.putFloat(i * 4, samples[i])
                DesktopSampleFormat.INT24, DesktopSampleFormat.INT32 -> error("playback lines are never opened so")
            }
        }
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun flush() {
        flushes.update { it + 1 }
        flushLine()
    }

    private fun flushLine() {
        try {
            line.flush()
        } catch (_: Exception) {
            // A closed or vanished line holds nothing to discard.
        }
    }

    override fun close() = stream.close()
}
