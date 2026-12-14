@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A line that returns nothing this many times in a row while running is treated as lost (about two seconds). */
internal const val MAX_EMPTY_TRANSFERS: Int = 200

private const val EMPTY_TRANSFER_BACKOFF_MILLIS: Long = 10L

internal val DesktopSampleFormat.bytes: Int
    get() = when (this) {
        DesktopSampleFormat.INT16 -> 2
        DesktopSampleFormat.FLOAT32 -> 4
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

    fun start() {
        thread.start()
    }

    fun halt() {
        halt.value = true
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
private abstract class PumpedStream(private val name: String) : DesktopStream {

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
            pump = Pump(name, pump, ::run).also { it.start() }
        }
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
) : DesktopCaptureStream {

    private val stream = object : PumpedStream("kmptoolkit-capture") {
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
                val read: Int = line.read(raw, raw.size)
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
) : DesktopRenderStream {

    /** Bumped by [flush]: a block read before it must not be played after it. */
    private val flushes: MutableStateFlow<Int> = MutableStateFlow(0)

    private val stream = object : PumpedStream("kmptoolkit-render") {
        private val frameBytes: Int = format.channelCount * format.sampleFormat.bytes
        private val raw: ByteArray = ByteArray(framesPerBuffer * frameBytes)
        private val samples: FloatArray = FloatArray(framesPerBuffer * format.channelCount)
        override val format: DesktopStreamFormat get() = this@JavaSoundRenderStream.format

        // The block still to be written, kept across stop and start. Touched only by the pump thread; thread start and
        // join order the runs.
        private var offset: Int = raw.size
        private var blockFlush: Int = 0

        override fun startLine() = line.start()

        override fun stopLine() = line.stop()

        override fun closeLine() = line.close()

        override fun report(error: DesktopAudioException) = source.onError(error)

        override fun transfer(pump: Pump) {
            val empty = EmptyTransfers()
            val view: ByteBuffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            while (!pump.halted) {
                if (blockFlush != flushes.value) offset = raw.size
                if (offset == raw.size) {
                    blockFlush = flushes.value
                    fill(view, framesPerBuffer)
                    offset = 0
                    if (pump.halted) return
                    // Flushed while it was read: not to be played.
                    if (blockFlush != flushes.value) continue
                }
                val written: Int = line.write(raw, offset, raw.size - offset)
                offset += written
                // A flush that landed during the write ran before these bytes reached the line.
                if (blockFlush != flushes.value) {
                    flushLine()
                    offset = raw.size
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
