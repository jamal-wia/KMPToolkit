package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStallWatch
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** How long a stream thread sleeps in the server connection when it has nothing to do. */
private const val IDLE_MILLIS: Int = 100

/** What a server that tells no latency is assumed to hold at most, so that a drain still ends. */
private const val UNTOLD_QUEUE_SECONDS: Int = 2

private const val NANOS_PER_SECOND: Long = 1_000_000_000L
private const val MICROS_PER_SECOND: Long = 1_000_000L
private const val NANOS_PER_MICRO: Long = 1_000L

/** Makes the stall watch of one stream, which asks [present] whether its device still serves. */
internal typealias Watches = (present: () -> Boolean) -> DesktopStallWatch

/**
 * What a stream connects. [follow] names the node it should be on now, for a stream the server does not move by itself;
 * `null` for the others.
 */
internal class Route(val spec: PulseStreamSpec, val follow: (() -> String?)? = null)

/**
 * Lifecycle of a stream whose connection is driven by a thread of its own, one per run from [start] to [stop]. The
 * connection is used by that thread while it runs and by the closer once it ended, never by two at once; other threads
 * only set what they want and wake it.
 */
internal abstract class LinuxStream(
    private val name: String,
    private val api: PulseApi,
    private val route: Route,
    private val watches: Watches,
) {
    private val lock: StateMachineLock = StateMachineLock()

    /** Grows with every piece of sound moved: what the stall watch counts. */
    protected val moved: MutableStateFlow<Long> = MutableStateFlow(0L)

    // Guarded by [lock].
    private var connection: PulseStream? = null
    private var worker: Worker? = null
    private var closed: Boolean = false

    private inner class Worker(private val previous: Worker?) : Runnable {
        val halt: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val failure: MutableStateFlow<DesktopAudioException?> = MutableStateFlow(null)

        /** The node a followed stream should move to. */
        val target: MutableStateFlow<String?> = MutableStateFlow(null)
        val thread: Thread = Thread(this, name).apply { isDaemon = true }
        var watching: Job? = null
        private var node: String? = null

        override fun run() {
            previous?.join()
            try {
                if (!halt.value) pump()
            } catch (error: Exception) {
                if (!halt.value) die(DesktopAudioException(DesktopAudioError.FAILED, error))
            } finally {
                watching?.cancel()
                finish(this)
            }
        }

        private fun pump() {
            var pulse: PulseStream = current() ?: return
            beforeRun(pulse)
            pulse.cork(false)
            node = pulse.deviceName
            while (!halt.value) {
                failure.value?.let { return die(it) }
                target.value?.let { wanted ->
                    target.value = null
                    if (node != wanted) pulse = moveTo(pulse, wanted) ?: return
                }
                val worked: Boolean = step(pulse)
                val error: Int = pulse.iterate(if (worked) 0 else IDLE_MILLIS)
                if (error != 0 && !halt.value) {
                    return die(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = error.toLong()))
                }
                val now: String? = pulse.deviceName
                if (now != node && now != null) {
                    node = now
                    movedTo(now)
                }
            }
            afterRun(pulse)
            pulse.cork(true)
        }

        /** Connects a followed stream to [wanted]; `null` when that failed, which lost the stream. */
        private fun moveTo(old: PulseStream, wanted: String): PulseStream? {
            val spec: PulseStreamSpec = route.spec
            val fresh: PulseStream = try {
                api.open(spec.on(wanted))
            } catch (error: DesktopAudioException) {
                die(error)
                return null
            }
            lock.exclusive { connection = fresh }
            old.dispose()
            fresh.cork(false)
            node = wanted
            movedTo(wanted)
            return fresh
        }

        private fun movedTo(node: String) {
            val device: DesktopDevice = describe(node) ?: DesktopDevice(node, node, isInput = true, isOutput = false)
            routeChanged(device)
        }

        /** The run is over before anybody stops it, so that start() tries again. */
        private fun die(error: DesktopAudioException) {
            halt.value = true
            current()?.cork(true)
            report(error)
        }

        fun join() {
            if (Thread.currentThread() === thread) return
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

    private fun current(): PulseStream? = lock.exclusive { connection }

    private fun describe(node: String): DesktopDevice? = try {
        val snapshot: PulseSnapshot = api.snapshot()
        snapshot.devices().firstOrNull { it.id == node }
    } catch (_: DesktopAudioException) {
        null
    }

    /** Connects; called once, by the factory. @throws DesktopAudioException when it cannot. */
    fun prepare() {
        val opened: PulseStream = api.open(route.spec)
        lock.exclusive { connection = opened }
    }

    /** Moves at most one piece of sound; `false` when there is nothing to do until the server says more. */
    protected abstract fun step(pulse: PulseStream): Boolean

    protected abstract fun report(error: DesktopAudioException)

    protected abstract fun routeChanged(device: DesktopDevice)

    protected open fun beforeRun(pulse: PulseStream) = Unit

    protected open fun afterRun(pulse: PulseStream) = Unit

    /** Wakes the running thread; safe from any thread. */
    protected fun wake() {
        lock.exclusive { connection?.wake() }
    }

    fun start() {
        lock.exclusive {
            val last: Worker? = worker
            if (closed || connection == null || (last != null && !last.halt.value)) return@exclusive
            val next = Worker(last)
            worker = next
            next.watching = watches { present(next) }.watch(progress = { moved.value }) { onStall(next) }
            next.thread.start()
        }
    }

    /**
     * Called once a second by the stall watch. A node that is gone ends its stream through the server, so this only
     * looks where a followed stream belongs.
     */
    private fun present(run: Worker): Boolean {
        val wanted: String = route.follow?.invoke() ?: return true
        run.target.value = wanted
        return true
    }

    private fun onStall(run: Worker) {
        if (run.halt.value) return
        run.failure.value = DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        wake()
    }

    fun stop() {
        val run: Worker? = lock.exclusive { halt() }
        run?.join()
    }

    fun close() {
        val run: Worker? = lock.exclusive {
            val stopped: Worker? = halt()
            closed = true
            stopped
        }
        run?.join()
        // Closed from the stream thread itself: that thread frees the connection when it ends.
        if (run?.thread !== Thread.currentThread()) release()
    }

    private fun finish(run: Worker) {
        if (lock.exclusive { closed && worker === run }) release()
    }

    private fun release() {
        lock.exclusive {
            connection?.dispose()
            connection = null
        }
    }

    /** Lock held. Returns the latest run, so every stop and close waits for it. */
    private fun halt(): Worker? {
        val run: Worker = worker ?: return null
        if (!run.halt.value) {
            run.halt.value = true
            run.watching?.cancel()
            connection?.wake()
        }
        return run
    }
}

/** A recording: the fragments of the server are cut into blocks of [framesPerBuffer] for [sink]. */
internal class LinuxCaptureStream(
    api: PulseApi,
    route: Route,
    watches: Watches,
    private val nanoTime: () -> Long,
    private val framesPerBuffer: Int,
    private val sink: DesktopCaptureSink,
) : DesktopCaptureStream {

    override val format: DesktopStreamFormat =
        DesktopStreamFormat(route.spec.sampleRate, route.spec.channelCount, DesktopSampleFormat.FLOAT32)

    private val block = FloatArray(framesPerBuffer * format.channelCount)

    // Stream thread only.
    private var filled: Int = 0
    private var blockTime: Long? = null
    private var gap: Long = 0L

    private val stream: LinuxStream = object : LinuxStream("kmptoolkit-pulse-capture", api, route, watches) {
        override fun step(pulse: PulseStream): Boolean {
            val fragment: PulseFragment = pulse.peek() ?: return false
            moved.update { it + 1 }
            take(fragment)
            return true
        }

        override fun beforeRun(pulse: PulseStream) {
            // What arrived before the previous stop is stale.
            pulse.flush()
            filled = 0
            gap = 0L
        }

        override fun report(error: DesktopAudioException) = sink.onError(error)

        override fun routeChanged(device: DesktopDevice) = sink.onRouteChanged(device)
    }

    private fun take(fragment: PulseFragment) {
        val channels: Int = format.channelCount
        val samples: FloatArray? = fragment.samples
        if (samples == null) {
            // What was before the hole goes out first, so that the gap stands where it is.
            deliver()
            gap += (fragment.length / channels).toLong()
            return
        }
        val first: Long? = fragment.ageMicros?.let { nanoTime() - it * NANOS_PER_MICRO }
        var at = 0
        while (at < fragment.length) {
            if (filled == 0) blockTime = first?.let { it + (at / channels) * NANOS_PER_SECOND / format.sampleRate }
            val count: Int = minOf(fragment.length - at, block.size - filled)
            samples.copyInto(block, filled, at, at + count)
            filled += count
            at += count
            if (filled == block.size) deliver()
        }
    }

    private fun deliver() {
        val frames: Int = filled / format.channelCount
        if (frames == 0) return
        val lost: Long = gap
        gap = 0L
        filled = 0
        sink.onAudio(block, frames, blockTime, lost)
    }

    /** @throws DesktopAudioException when the server refuses. */
    fun open(): LinuxCaptureStream {
        stream.prepare()
        return this
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun close() = stream.close()
}

/**
 * A playback: blocks of [source] are written as the server asks for them, padded with silence. What the server still
 * holds is taken off [DesktopRenderStream.playedFrames], so [DesktopRenderStream.latencyFrames] stays 0.
 */
internal class LinuxRenderStream(
    api: PulseApi,
    route: Route,
    watches: Watches,
    private val framesPerBuffer: Int,
    private val source: DesktopRenderSource,
) : DesktopRenderStream {

    override val format: DesktopStreamFormat =
        DesktopStreamFormat(route.spec.sampleRate, route.spec.channelCount, DesktopSampleFormat.FLOAT32)

    private val block = FloatArray(framesPerBuffer * format.channelCount)

    private val written: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)
    override val playedFrames: StateFlow<Long> = played.asStateFlow()

    /** Bumped by [flush]: a block read before it must not be queued after it. */
    private val flushes: MutableStateFlow<Int> = MutableStateFlow(0)

    // Stream thread only.
    private var flushed: Int = 0

    private val stream: LinuxStream = object : LinuxStream("kmptoolkit-pulse-render", api, route, watches) {
        override fun step(pulse: PulseStream): Boolean {
            discard(pulse)
            publish(pulse)
            if (pulse.writableSamples() < block.size) return false
            val flush: Int = flushes.value
            val given: Int = source.read(block, framesPerBuffer).coerceIn(0, framesPerBuffer)
            block.fill(0f, given * format.channelCount, block.size)
            written.update { it + framesPerBuffer }
            if (flush != flushes.value) {
                // Flushed while it was read: discarded, which counts as played.
                played.update { maxOf(it, written.value) }
                return true
            }
            val error: Int = pulse.write(block, block.size)
            if (error != 0) throw DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = error.toLong())
            moved.update { it + 1 }
            return true
        }

        override fun beforeRun(pulse: PulseStream) = discard(pulse)

        override fun afterRun(pulse: PulseStream) {
            discard(pulse)
            publish(pulse)
        }

        override fun report(error: DesktopAudioException) = source.onError(error)

        override fun routeChanged(device: DesktopDevice) = source.onRouteChanged(device)
    }

    private fun discard(pulse: PulseStream) {
        val wanted: Int = flushes.value
        if (wanted == flushed) return
        flushed = wanted
        pulse.flush()
    }

    private fun publish(pulse: PulseStream) {
        val total: Long = written.value
        val rate: Long = format.sampleRate.toLong()
        val queued: Long = pulse.latencyMicros()?.let { it * rate / MICROS_PER_SECOND } ?: (rate * UNTOLD_QUEUE_SECONDS)
        played.update { maxOf(it, total - queued) }
    }

    /** @throws DesktopAudioException when the server refuses. */
    fun open(): LinuxRenderStream {
        stream.prepare()
        return this
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun flush() {
        flushes.update { it + 1 }
        played.update { maxOf(it, written.value) }
    }

    override fun close() = stream.close()
}
