package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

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
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

/** Makes the stall watch of one stream, which asks [present] whether its device still serves. */
internal typealias Watches = (present: () -> Boolean) -> DesktopStallWatch

/**
 * A client with the silent playback that keeps the audio engine running for it: a loopback capture gets nothing while
 * nothing plays, and the echo canceller needs a playback to listen to.
 */
internal class WinOpened<C : WinClient>(val client: C, private var keeper: WinRenderClient? = null) {
    private var silence: FloatArray = FloatArray(0)

    fun start() {
        keeper?.let { running ->
            runCatching {
                feed()
                running.start()
            }.onFailure { drop() }
        }
        try {
            client.start()
        } catch (error: DesktopAudioException) {
            keeper?.stop()
            throw error
        }
    }

    /** Tops the silence up; a keeper that fails is given up, not the stream. */
    fun feed() {
        val output: WinRenderClient = keeper ?: return
        try {
            val room: Int = output.bufferFrames - output.queuedFrames()
            if (room <= 0) return
            if (silence.size < room * output.channelCount) silence = FloatArray(output.bufferFrames * output.channelCount)
            output.write(silence, room)
        } catch (_: DesktopAudioException) {
            drop()
        }
    }

    private fun drop() {
        keeper?.dispose()
        keeper = null
    }

    fun stop() {
        client.stop()
        keeper?.stop()
    }

    fun dispose() {
        client.dispose()
        drop()
    }
}

/** Which endpoint a stream is on and how to open it on another one. */
internal class WinRoute<C : WinClient>(
    /** The default endpoint now, when the stream follows it; `null` otherwise. */
    val follow: (() -> WinEndpoint?)?,
    /** The endpoint the stream starts on, `null` for one that is not tied to a device. */
    val initial: String?,
    val open: (endpoint: String?, signal: WinSignal) -> WinOpened<C>,
)

/**
 * Lifecycle of a stream pumped by a thread of its own, one per run from [start] to [stop]. While a run lives only its
 * thread touches the client; [stop] and [close] wait for it first.
 */
internal abstract class WinStream<C : WinClient>(
    private val name: String,
    private val api: WasapiApi,
    private val route: WinRoute<C>,
    private val watches: Watches,
) {
    private val lock: StateMachineLock = StateMachineLock()
    private val signal: WinSignal = api.signal()

    /** Grows while sound moves: what the stall watch counts. */
    protected val progress: MutableStateFlow<Long> = MutableStateFlow(0L)

    private val endpoint: MutableStateFlow<String?> = MutableStateFlow(route.initial)
    private val moveTo: MutableStateFlow<WinEndpoint?> = MutableStateFlow(null)

    // Written by the running thread, or with no run alive.
    private var current: WinOpened<C>? = null

    // Guarded by [lock].
    private var worker: Worker? = null
    private var closed: Boolean = false

    private inner class Worker(private val previous: Worker?) : Runnable {
        val halt: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val failure: MutableStateFlow<DesktopAudioException?> = MutableStateFlow(null)
        val disposes: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val thread: Thread = Thread(this, name).apply { isDaemon = true }
        var watching: Job? = null

        override fun run() {
            previous?.join()
            try {
                while (!halt.value) {
                    try {
                        pump()
                    } catch (error: DesktopAudioException) {
                        if (halt.value) break
                        // The default device may be gone before the watch saw the new one.
                        if (error.error != DesktopAudioError.DEVICE_LOST || !moveToDefault()) throw error
                    }
                }
            } catch (error: DesktopAudioException) {
                die(error)
            } catch (error: Exception) {
                die(DesktopAudioException(DesktopAudioError.FAILED, error))
            } finally {
                watching?.cancel()
                if (disposes.value) release()
            }
        }

        private fun pump() {
            failure.value?.let { throw it }
            moveTo.getAndUpdate { null }?.let { move(it) }
            val opened: WinOpened<C> = current ?: return
            opened.feed()
            step(opened.client, halt)
            if (!halt.value && failure.value == null && moveTo.value == null) signal.await()
        }

        private fun die(error: DesktopAudioException) {
            val report: Boolean = lock.exclusive {
                if (halt.value) {
                    false
                } else {
                    halt.value = true
                    current?.stop()
                    true
                }
            }
            if (report) report(error)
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

    /** Opens the client; called once, by the factory. */
    protected fun prepare(): C {
        try {
            return route.open(route.initial, signal).also { current = it }.client
        } catch (error: DesktopAudioException) {
            signal.close()
            throw error
        }
    }

    /** Moves what is waiting; returns without blocking. Stream thread only. */
    protected abstract fun step(client: C, halt: StateFlow<Boolean>)

    protected abstract fun report(error: DesktopAudioException)

    protected abstract fun routeChanged(device: DesktopDevice)

    /** Before a run: what arrived while stopped is stale. */
    protected open fun beforeStart(client: C) = Unit

    /** After a client was started. */
    protected open fun afterStart(client: C) = Unit

    private fun moveToDefault(): Boolean {
        val target: WinEndpoint = route.follow?.invoke()?.takeIf { it.device.id != endpoint.value } ?: return false
        move(target)
        return true
    }

    /** Stream thread. @throws DesktopAudioException `DEVICE_LOST` when [target] cannot take over. */
    private fun move(target: WinEndpoint) {
        val old: WinOpened<C> = current ?: return
        val fresh: WinOpened<C> = try {
            route.open(target.device.id, signal)
        } catch (error: DesktopAudioException) {
            throw DesktopAudioException(DesktopAudioError.DEVICE_LOST, error, error.platformCode)
        }
        old.stop()
        if (fresh.client.sampleRate != old.client.sampleRate || fresh.client.channelCount != old.client.channelCount) {
            fresh.dispose()
            throw DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        }
        try {
            fresh.start()
        } catch (error: DesktopAudioException) {
            fresh.dispose()
            throw DesktopAudioException(DesktopAudioError.DEVICE_LOST, error, error.platformCode)
        }
        old.dispose()
        current = fresh
        endpoint.value = target.device.id
        afterStart(fresh.client)
        routeChanged(target.device)
    }

    fun start() {
        val previous: Worker? = lock.exclusive { worker }
        if (previous != null && !previous.halt.value) return
        previous?.join()
        lock.exclusive {
            val opened: WinOpened<C> = current ?: return@exclusive
            if (closed || worker !== previous) return@exclusive
            beforeStart(opened.client)
            opened.start()
            afterStart(opened.client)
            val next = Worker(previous)
            worker = next
            next.watching = watches(::present).watch(progress = { progress.value }) { onStall(next) }
            next.thread.start()
        }
    }

    /**
     * Called once a second by the stall watch: whether the device of the stream still serves. A stream that follows the
     * default is told to move when the default is another device now.
     */
    fun present(): Boolean {
        val follow: (() -> WinEndpoint?) = route.follow
            ?: return endpoint.value?.let(api::isActive) ?: true
        val now: WinEndpoint = follow() ?: return false
        if (now.device.id == endpoint.value) return api.isActive(now.device.id)
        lock.submit {
            if (!closed) {
                moveTo.value = now
                signal.set()
            }
        }
        return true
    }

    private fun onStall(run: Worker) {
        lock.submit {
            if (worker === run && !run.halt.value) {
                run.failure.value = DesktopAudioException(DesktopAudioError.DEVICE_LOST)
                signal.set()
            }
        }
    }

    fun stop() {
        val run: Worker = lock.exclusive { halt() } ?: return
        run.join()
        lock.exclusive {
            if (worker === run && !closed) {
                current?.stop()
                afterStop()
            }
        }
    }

    /** No run is alive; lock held. */
    protected open fun afterStop() = Unit

    /** Runs [block] on the client when no run is alive, and tells whether one was. */
    protected fun whenStopped(block: (C) -> Unit): Boolean = lock.exclusive {
        val run: Worker? = worker
        if (run != null && !run.halt.value) return@exclusive false
        if (!closed) current?.let { block(it.client) }
        true
    }

    protected val client: C? get() = current?.client

    protected fun wake() {
        lock.submit { if (!closed) signal.set() }
    }

    fun close() {
        val run: Worker? = lock.exclusive {
            val stopped: Worker? = halt()
            if (!closed) {
                closed = true
                // Closed from its own callback the thread is still inside the client: it releases it when it leaves.
                if (stopped != null && Thread.currentThread() === stopped.thread) {
                    stopped.disposes.value = true
                    current?.stop()
                }
            }
            stopped
        }
        if (run != null && Thread.currentThread() === run.thread) return
        run?.join()
        release()
    }

    private fun release() {
        lock.exclusive {
            val opened: WinOpened<C> = current ?: return@exclusive
            current = null
            opened.stop()
            opened.dispose()
            signal.close()
        }
    }

    /** Lock held. Returns the latest run, so every stop and close waits for it. */
    private fun halt(): Worker? {
        val run: Worker = worker ?: return null
        if (!run.halt.value) {
            run.halt.value = true
            run.watching?.cancel()
            signal.set()
        }
        return run
    }
}

/**
 * A capture: packets are gathered into blocks of [framesPerBuffer] for [sink]. [counts] is whether only received sound
 * counts as progress; a loopback may be silent for long, so there the thread's own rounds count.
 */
internal class WinCaptureStream(
    api: WasapiApi,
    route: WinRoute<WinCaptureClient>,
    watches: Watches,
    private val framesPerBuffer: Int,
    private val counts: Boolean,
    private val sink: DesktopCaptureSink,
) : DesktopCaptureStream {

    private lateinit var block: FloatArray

    override lateinit var format: DesktopStreamFormat
        private set

    private val readBack: MutableStateFlow<Map<DesktopVoiceFeature, Boolean>> = MutableStateFlow(emptyMap())
    override val applied: StateFlow<Map<DesktopVoiceFeature, Boolean>> = readBack.asStateFlow()

    // Stream thread only.
    private var expectedPosition: Long? = null
    private var gap: Long = 0
    private var buffered: Int = 0

    private val stream: WinStream<WinCaptureClient> = object : WinStream<WinCaptureClient>(
        "kmptoolkit-win-capture",
        api,
        route,
        watches,
    ) {
        override fun step(client: WinCaptureClient, halt: StateFlow<Boolean>) {
            if (!counts) progress.update { it + 1 }
            client.read { samples, frames, timeNanos, devicePosition, discontinuity ->
                if (counts) progress.update { it + 1 }
                noteGap(devicePosition, frames, discontinuity)
                deliver(samples, frames, timeNanos, halt)
                !halt.value
            }
        }

        private fun deliver(samples: MemorySegment, frames: Int, timeNanos: Long?, halt: StateFlow<Boolean>) {
            val channels: Int = format.channelCount
            // The time of the first frame of the block being filled, which may have come before this packet.
            var next: Long? = timeNanos?.let { it - nanosOf(buffered.toLong()) }
            var done = 0
            while (done < frames && !halt.value) {
                val take: Int = minOf(frames - done, framesPerBuffer - buffered)
                MemorySegment.copy(
                    samples,
                    ValueLayout.JAVA_FLOAT_UNALIGNED,
                    done.toLong() * channels * Float.SIZE_BYTES,
                    block,
                    buffered * channels,
                    take * channels,
                )
                done += take
                buffered += take
                if (buffered == framesPerBuffer) {
                    buffered = 0
                    val lost: Long = gap
                    gap = 0
                    val time: Long? = next
                    next = next?.plus(nanosOf(framesPerBuffer.toLong()))
                    sink.onAudio(block, framesPerBuffer, time, lost)
                }
            }
        }

        override fun report(error: DesktopAudioException) = sink.onError(error)

        override fun routeChanged(device: DesktopDevice) {
            expectedPosition = null
            sink.onRouteChanged(device)
        }

        override fun beforeStart(client: WinCaptureClient) {
            buffered = 0
            gap = 0
            expectedPosition = null
        }

        override fun afterStart(client: WinCaptureClient) {
            readBack.value = client.applied()
        }

        fun openStream() {
            val client: WinCaptureClient = prepare()
            format = DesktopStreamFormat(client.sampleRate, client.channelCount, DesktopSampleFormat.FLOAT32)
            block = FloatArray(framesPerBuffer * client.channelCount)
            readBack.value = client.applied()
        }
    }.also { it.openStream() }

    // The first packet of a run has the flag too, with nothing before it to have lost.
    private fun noteGap(position: Long?, frames: Int, discontinuity: Boolean) {
        val expected: Long? = expectedPosition
        if (discontinuity && position != null && expected != null && position > expected) gap += position - expected
        expectedPosition = position?.plus(frames)
    }

    private fun nanosOf(frames: Long): Long = frames * NANOS_PER_SECOND / format.sampleRate

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun close() = stream.close()
}

/**
 * A playback: the thread keeps the device buffer full with blocks of [source]. [DesktopRenderStream.playedFrames] is
 * what was handed over less what still waits in the buffer.
 */
internal class WinRenderStream(
    api: WasapiApi,
    route: WinRoute<WinRenderClient>,
    watches: Watches,
    private val framesPerBuffer: Int,
    private val source: DesktopRenderSource,
) : DesktopRenderStream {

    private lateinit var block: FloatArray

    override lateinit var format: DesktopStreamFormat
        private set

    override var latencyFrames: Long = 0L
        private set

    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)
    override val playedFrames: StateFlow<Long> = played.asStateFlow()

    /** Bumped by [flush]: what was read before it must not be played after it. */
    private val flushes: MutableStateFlow<Int> = MutableStateFlow(0)

    // Stream thread, or no run alive.
    private var flushed: Int = 0
    private var handed: Long = 0

    private val stream = object : WinStream<WinRenderClient>("kmptoolkit-win-render", api, route, watches) {
        override fun step(client: WinRenderClient, halt: StateFlow<Boolean>) {
            if (flushes.value != flushed) {
                client.stop()
                discard(client)
                client.start()
            }
            publish(handed - client.queuedFrames())
            val chunk: Int = minOf(framesPerBuffer, client.bufferFrames)
            while (!halt.value && client.bufferFrames - client.queuedFrames() >= chunk) {
                val flush: Int = flushes.value
                val given: Int = source.read(block, chunk).coerceIn(0, chunk)
                block.fill(0f, given * format.channelCount, chunk * format.channelCount)
                handed += chunk
                if (flush != flushes.value) break
                client.write(block, chunk)
                progress.update { it + chunk }
            }
        }

        override fun report(error: DesktopAudioException) = source.onError(error)

        // What waited in the old device is gone with it.
        override fun routeChanged(device: DesktopDevice) {
            publish(handed)
            source.onRouteChanged(device)
        }

        override fun afterStart(client: WinRenderClient) {
            latencyFrames = client.latencyFrames
        }

        override fun afterStop() {
            val stopped: WinRenderClient = client ?: return
            if (flushes.value != flushed) discard(stopped) else publish(handed - stopped.queuedFrames())
        }

        fun openStream() {
            val client: WinRenderClient = prepare()
            format = DesktopStreamFormat(client.sampleRate, client.channelCount, DesktopSampleFormat.FLOAT32)
            block = FloatArray(framesPerBuffer * client.channelCount)
            latencyFrames = client.latencyFrames
        }

        fun flushNow() {
            if (!whenStopped(::discard)) wake()
        }
    }.also { it.openStream() }

    private fun discard(client: WinRenderClient) {
        flushed = flushes.value
        client.reset()
        publish(handed)
    }

    private fun publish(reached: Long) {
        played.update { maxOf(it, reached) }
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun flush() {
        flushes.update { it + 1 }
        stream.flushNow()
    }

    override fun close() = stream.close()
}
