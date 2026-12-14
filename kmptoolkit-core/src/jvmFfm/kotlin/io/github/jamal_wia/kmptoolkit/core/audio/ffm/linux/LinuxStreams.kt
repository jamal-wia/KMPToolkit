package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStallWatch
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** How long a stream thread sleeps in the server connection when it has nothing to do. */
private const val IDLE_MILLIS: Int = 100

/** What a server that tells no latency is assumed to hold at most, so that a drain still ends. */
private const val UNTOLD_QUEUE_SECONDS: Int = 2

private const val NANOS_PER_SECOND: Long = 1_000_000_000L
private const val MICROS_PER_SECOND: Long = 1_000_000L
private const val NANOS_PER_MICRO: Long = 1_000L

/** `PA_ERR_CONNECTIONTERMINATED` and `PA_ERR_KILLED`. */
internal const val PULSE_CONNECTION_TERMINATED: Int = 11
internal const val PULSE_STREAM_KILLED: Int = 12

/**
 * What a `pa_error` of a running stream means: a server that went away is not a lost device, which is still there when
 * it comes back.
 */
private fun streamFailure(code: Int): DesktopAudioException = DesktopAudioException(
    if (code == PULSE_CONNECTION_TERMINATED) DesktopAudioError.FAILED else DesktopAudioError.DEVICE_LOST,
    platformCode = code.toLong(),
)

/** How often a running stream asks what is plugged into its node: a pulled jack must not feed a speaker for long. */
private const val PORT_LOOK_NANOS: Long = NANOS_PER_SECOND / 10

/** A followed recording that received nothing for longer than this lost that time. */
private const val SILENCE_NANOS: Long = NANOS_PER_SECOND

/** A bound on the stale fragments dropped before a run, far above what a client queue holds. */
private const val STALE_FRAGMENTS_MAX: Int = 10_000

/** Makes the stall watch of one stream, which asks [present] whether its device still serves. */
internal typealias Watches = (present: () -> Boolean) -> DesktopStallWatch

/** A node as a device of a stream that captures or plays on it, as [fresh] shows it when the server just told. */
internal typealias Describes = (node: String, capture: Boolean, fresh: PulseNode?) -> DesktopDevice

/**
 * What a stream connects. [follow] names the node it should be on now, for a stream the server does not move by itself;
 * `null` for the others. A stream on a node [mayBeSilent] says yes to is not lost for sending nothing. [gone] says that
 * the node a stream was pinned to no longer exists: a server may keep such a stream running on something else.
 */
internal class Route(
    val spec: PulseStreamSpec,
    val follow: (() -> String?)? = null,
    val mayBeSilent: (node: String) -> Boolean = { false },
    val gone: () -> Boolean = { false },
    /** The node the caller believes the first run is on; a server that chose another one is reported. */
    val expected: String? = null,
    /** What was last known to be plugged into a node, which the running stream then looks after; `null`: not known. */
    val kindOf: (node: String) -> DesktopDeviceKind? = { null },
)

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
    private val describes: Describes,
    private val nanoTime: () -> Long,
) {
    private val lock: StateMachineLock = StateMachineLock()

    /** Grows with every piece of sound moved: what the stall watch counts. */
    private val moved: MutableStateFlow<Long> = MutableStateFlow(0L)

    protected fun progressed() {
        moved.update { it + 1 }
    }

    private val connectedTo: MutableStateFlow<String?> = MutableStateFlow(null)

    /** The node the server connected the stream to, as last seen; safe from any thread. */
    val connectedNode: String? get() = connectedTo.value

    /** The node a stream that must stay where it was opened is on; `null` for one that may move. */
    private var pinnedTo: String? = null

    // Guarded by [lock].
    private var connection: PulseStream? = null
    private var worker: Worker? = null
    private var closed: Boolean = false

    private inner class Worker(private val previous: Worker?) : Runnable {
        val halt: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val failure: MutableStateFlow<DesktopAudioException?> = MutableStateFlow(null)

        /** The node a followed stream should move to. */
        val target: MutableStateFlow<String?> = MutableStateFlow(null)

        /** A followed stream the server ended, waiting for a node to move to; the stall watch bounds the wait. */
        val orphaned: MutableStateFlow<Boolean> = MutableStateFlow(false)
        // Stream thread only: the kind of the node in use as last reported, and when it was last asked for.
        private var kind: DesktopDeviceKind? = null
        private var lookedAt: Long? = null
        val thread: Thread = Thread(this, name).apply { isDaemon = true }
        var watching: Job? = null
        val node: MutableStateFlow<String?> = MutableStateFlow(route.spec.device)

        override fun run() {
            previous?.join()
            try {
                if (!halt.value) pump()
            } catch (error: DesktopAudioException) {
                if (!halt.value) die(error)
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
            node.value = pulse.deviceName
            connectedTo.value = pulse.deviceName
            // Only the first run is compared: a later one starts where the earlier one reported it was.
            kind = node.value?.let(route.kindOf)
            if (previous == null) reportUnexpected(pulse)
            while (!halt.value) {
                failure.value?.let { return die(it) }
                // Looked at before anything is taken: nothing of another device is delivered.
                if (rerouted(pulse)) return die(DesktopAudioException(DesktopAudioError.DEVICE_LOST))
                target.getAndUpdate { null }?.let { wanted ->
                    if (orphaned.value) {
                        // A node that cannot be opened yet is tried again at the next look.
                        pulse = reopen(pulse, wanted) ?: pulse
                    } else if (node.value != wanted) {
                        pulse = moveTo(pulse, wanted) ?: return
                    }
                }
                if (!orphaned.value) lookAtPort(pulse)
                val worked: Boolean = !orphaned.value && step(pulse)
                val error: Int = pulse.iterate(if (worked) 0 else IDLE_MILLIS)
                if (orphaned.value) continue
                if (error != 0 && !halt.value) {
                    // A server that moves nothing by itself ends the stream of a removed node: a followed one waits
                    // for the node that takes its place.
                    if (route.follow == null || error == PULSE_CONNECTION_TERMINATED) return die(streamFailure(error))
                    beforeMove()
                    orphaned.value = true
                    continue
                }
                val now: String? = pulse.deviceName
                if (pinnedTo == null && now != node.value && now != null) {
                    node.value = now
                    connectedTo.value = now
                    movedTo(pulse, now)
                }
            }
            afterRun(pulse)
            pulse.cork(true)
        }

        private fun reportUnexpected(pulse: PulseStream) {
            val expected: String = route.expected ?: return
            val connected: String = pulse.deviceName ?: return
            if (connected != expected) movedTo(pulse, connected)
        }

        /** A jack pulled out or plugged in changes what a node is without changing the node. */
        private fun lookAtPort(pulse: PulseStream) {
            val before: DesktopDeviceKind = kind ?: return
            val time: Long = nanoTime()
            if (lookedAt?.let { time - it < PORT_LOOK_NANOS } == true) return
            lookedAt = time
            val fresh: PulseNode = pulse.node()?.takeIf { it.name == node.value } ?: return
            val device: DesktopDevice = describes(fresh.name, route.spec.capture, fresh)
            if (device.kind == before) return
            kind = device.kind
            routeChanged(device)
        }

        /** Connects a followed stream to [wanted]; `null` when that failed, which lost the stream. */
        private fun moveTo(old: PulseStream, wanted: String): PulseStream? {
            beforeMove()
            val fresh: PulseStream = try {
                api.open(route.spec.on(wanted))
            } catch (error: DesktopAudioException) {
                die(error)
                return null
            }
            return adopt(old, fresh, wanted)
        }

        /** Replaces the ended stream of a followed node; `null` when [wanted] cannot be opened now. */
        private fun reopen(old: PulseStream, wanted: String): PulseStream? {
            val fresh: PulseStream = try {
                api.open(route.spec.on(wanted))
            } catch (_: DesktopAudioException) {
                return null
            }
            orphaned.value = false
            return adopt(old, fresh, wanted)
        }

        private fun adopt(old: PulseStream, fresh: PulseStream, wanted: String): PulseStream {
            lock.exclusive { connection = fresh }
            connectedTo.value = fresh.deviceName
            old.dispose()
            fresh.cork(false)
            afterMove()
            if (node.value != wanted) {
                node.value = wanted
                movedTo(fresh, wanted)
            }
            return fresh
        }

        private fun movedTo(pulse: PulseStream, node: String) {
            val device: DesktopDevice =
                describes(node, route.spec.capture, pulse.node()?.takeIf { it.name == node })
            kind = device.kind.takeIf { route.kindOf(node) != null }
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

    /** A server may move a pinned stream off a removed node instead of ending it. */
    private fun rerouted(pulse: PulseStream): Boolean {
        val opened: String = pinnedTo ?: return false
        val now: String = pulse.deviceName ?: return false
        return now != opened
    }

    /** Connects; called once, by the factory. @throws DesktopAudioException when it cannot. */
    fun prepare() {
        val opened: PulseStream = api.open(route.spec)
        if (route.spec.pinned && route.follow == null) pinnedTo = opened.deviceName
        connectedTo.value = opened.deviceName
        lock.exclusive { connection = opened }
    }

    /** Moves at most one piece of sound; `false` when there is nothing to do until the server says more. */
    protected abstract fun step(pulse: PulseStream): Boolean

    protected abstract fun report(error: DesktopAudioException)

    protected abstract fun routeChanged(device: DesktopDevice)

    protected open fun beforeRun(pulse: PulseStream) = Unit

    protected open fun afterRun(pulse: PulseStream) = Unit

    /** A followed stream is about to leave its node, then it flows from the new one. */
    protected open fun beforeMove() = Unit

    protected open fun afterMove() = Unit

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
            next.watching = watches { present(next) }.watch(
                progress = { moved.value },
                waiting = { next.orphaned.value || next.node.value?.let(route.mayBeSilent) != true },
            ) { onStall(next) }
            next.thread.start()
        }
    }

    /**
     * Called once a second by the stall watch: `false` ends a pinned stream whose node is gone, and a followed stream is
     * told where it belongs.
     */
    private fun present(run: Worker): Boolean {
        if (route.gone()) return false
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
    describes: Describes,
    private val nanoTime: () -> Long,
    private val framesPerBuffer: Int,
    private val sink: DesktopCaptureSink,
    override val deviceSampleRate: Int? = null,
    override val deviceChannelCount: Int? = null,
) : DesktopCaptureStream {

    override val format: DesktopStreamFormat =
        DesktopStreamFormat(route.spec.sampleRate, route.spec.channelCount, DesktopSampleFormat.FLOAT32)

    private val block = FloatArray(framesPerBuffer * format.channelCount)

    override val connectedDeviceId: String? get() = stream.connectedNode

    // Stream thread only.
    private var filled: Int = 0
    private var blockTime: Long? = null
    private var gap: Long = 0L

    /** When the frame after the last one taken should have been captured; `null` while no time was told. */
    private var nextTime: Long? = null
    private var moveStarted: Long = 0L
    private var moveNanos: Long = 0L

    /** The next fragment is the first after a move. */
    private var justMoved: Boolean = false

    /** A followed recording measures what it did not receive: across a move, or while its output sent nothing. */
    private val followed: Boolean = route.follow != null

    private val stream: LinuxStream = object : LinuxStream("kmptoolkit-pulse-capture", api, route, watches, describes, nanoTime) {
        override fun step(pulse: PulseStream): Boolean {
            val fragment: PulseFragment = pulse.peek() ?: return false
            progressed()
            take(fragment)
            return true
        }

        override fun beforeMove() {
            // What the old node delivered goes out under its own time.
            deliver()
            moveStarted = nanoTime()
        }

        override fun afterMove() {
            moveNanos = nanoTime() - moveStarted
            justMoved = true
        }

        override fun beforeRun(pulse: PulseStream) {
            // What arrived before the previous stop is stale: the flush resets the server, the peeks empty the client.
            pulse.flush()
            var left: Int = STALE_FRAGMENTS_MAX
            while (left > 0 && pulse.peek() != null) left--
            filled = 0
            gap = 0L
            nextTime = null
            justMoved = false
        }

        override fun report(error: DesktopAudioException) = sink.onError(error)

        override fun routeChanged(device: DesktopDevice) = sink.onRouteChanged(device)
    }

    private fun take(fragment: PulseFragment) {
        val channels: Int = format.channelCount
        val samples: FloatArray? = fragment.samples
        val first: Long? = fragment.ageMicros?.let { nanoTime() - it * NANOS_PER_MICRO }
        if (followed) measureSilence(first)
        val frames: Int = fragment.length / channels
        nextTime = (first ?: nextTime)?.plus(framesNanos(frames))
        if (samples == null) {
            // What was before the hole goes out first, so that the gap stands where it is.
            deliver()
            gap += frames.toLong()
            return
        }
        var at = 0
        while (at < fragment.length) {
            if (filled == 0) blockTime = first?.let { it + framesNanos(at / channels) }
            val count: Int = minOf(fragment.length - at, block.size - filled)
            samples.copyInto(block, filled, at, at + count)
            filled += count
            at += count
            if (filled == block.size) deliver()
        }
    }

    private fun framesNanos(frames: Int): Long = frames * NANOS_PER_SECOND / format.sampleRate

    /**
     * Counts the time between the last frame taken and one captured at [first] as lost: any such time across a move,
     * and only a long one otherwise, since the times are estimates. A move with no time told lost what it lasted.
     */
    private fun measureSilence(first: Long?) {
        val afterMove: Boolean = justMoved
        justMoved = false
        val since: Long? = nextTime
        val lost: Long = when {
            since != null && first != null -> (first - since).takeIf { afterMove || it > SILENCE_NANOS } ?: 0L
            afterMove -> moveNanos
            else -> 0L
        }
        if (lost <= 0L) return
        deliver()
        gap += lost / NANOS_PER_MICRO * format.sampleRate / MICROS_PER_SECOND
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
    describes: Describes,
    nanoTime: () -> Long,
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

    private val stream: LinuxStream = object : LinuxStream("kmptoolkit-pulse-render", api, route, watches, describes, nanoTime) {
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
            if (error != 0) throw streamFailure(error)
            progressed()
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
