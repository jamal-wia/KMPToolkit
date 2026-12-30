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

/** How often, and how far apart, a stream tries to open an invalidated device again: about five seconds. */
internal const val REOPEN_ATTEMPTS: Int = 20
internal const val REOPEN_PAUSE_MILLIS: Int = 250

/** How many of them a stream on the default device waits for its own, absent device before it takes another default. */
internal const val FOLLOW_GRACE_ATTEMPTS: Int = 8

/** How far behind the clock a source that says nothing is filled with silence: later packets are not that late. */
internal const val FILL_LAG_NANOS: Long = 200_000_000L

/** How much later than expected a packet of such a source may start before the difference counts as silence. */
private const val FILL_JITTER_NANOS: Long = 20_000_000L

/** Makes the stall watch of one stream, which asks [present] whether its device still serves. */
internal typealias Watches = (present: () -> Boolean) -> DesktopStallWatch

/**
 * A silent playback that keeps the audio engine running for a capture: a loopback gets nothing while nothing plays,
 * and the echo canceller needs a playback to listen to. It plays on the device [target] names; [open] returns `null`
 * when that cannot be opened, and the capture then runs without one until [renew] finds it can.
 *
 * Used by one thread at a time.
 */
internal class WinKeeper(
    private val target: () -> String?,
    private val open: (String) -> WinRenderClient?,
) {
    /** The device the silence plays on. */
    var device: String? = null
        private set
    private var output: WinRenderClient? = null
    private var running: Boolean = false
    private var silence: FloatArray = FloatArray(0)

    init {
        take(wanted())
    }

    private fun wanted(): String? = try {
        target()
    } catch (_: DesktopAudioException) {
        device
    }

    private fun take(id: String?) {
        device = id
        output = id?.let(open)
    }

    fun start() {
        running = true
        val player: WinRenderClient = output ?: return
        try {
            feed()
            player.start()
        } catch (_: DesktopAudioException) {
            drop()
        }
    }

    /** Tops the silence up; a playback that fails is given up, not the capture. */
    fun feed() {
        val player: WinRenderClient = output ?: return
        try {
            val room: Int = player.bufferFrames - player.queuedFrames()
            if (room <= 0) return
            if (silence.size < room * player.channelCount) {
                silence = FloatArray(player.bufferFrames * player.channelCount)
            }
            player.write(silence, room)
        } catch (_: DesktopAudioException) {
            drop()
        }
    }

    /** Opens the playback again where it was lost or the wanted device is another one; tells whether it is. */
    fun renew(): Boolean {
        val id: String? = wanted()
        val moved: Boolean = id != device
        if (!moved && output != null) return false
        drop()
        take(id)
        if (running) start()
        return moved
    }

    fun stop() {
        running = false
        output?.stop()
    }

    fun drop() {
        output?.dispose()
        output = null
    }
}

/**
 * A client with its [keeper]. [followsKeeper] says the client listens to the device the keeper plays on, so it is
 * restarted when that device changes.
 */
internal class WinOpened<C : WinClient>(
    val client: C,
    private val keeper: WinKeeper? = null,
    private val followsKeeper: Boolean = false,
) {
    fun start() {
        // The device the silence plays on may have changed since the client was opened.
        keeper?.renew()
        keeper?.start()
        try {
            startClient()
        } catch (error: DesktopAudioException) {
            keeper?.stop()
            throw error
        }
    }

    fun feed() {
        keeper?.feed()
    }

    private fun startClient() {
        if (followsKeeper) client.listenTo(keeper?.device)
        client.start()
    }

    /** @throws DesktopAudioException when the client cannot start again. */
    fun renew() {
        val moved: Boolean = keeper?.renew() ?: return
        if (moved && followsKeeper) {
            client.stop()
            startClient()
        }
    }

    fun stop() {
        client.stop()
        keeper?.stop()
    }

    fun dispose() {
        client.dispose()
        keeper?.drop()
    }
}

/** How a stream that is on the default device finds it: its id, and only when that changes, its description. */
internal class WinFollow(
    val defaultId: () -> String?,
    val describe: (id: String) -> WinEndpoint?,
)

/** Which endpoint a stream is on and how to open it on another one. */
internal class WinRoute<C : WinClient>(
    /** `null` when the stream does not follow the default. */
    val follow: WinFollow?,
    /** The endpoint the stream starts on, `null` for one that is not tied to a device. */
    val initial: String?,
    /** Whether the clients have a [WinKeeper] to look after. */
    val keeps: Boolean = false,
    /** The device of the start to tell about, where it is not the one the system would name as its default. */
    val announce: () -> DesktopDevice? = { null },
    /** Opens a client on [endpoint]; [keep], when given, is the client whose format the new one has to have. */
    val open: (endpoint: String?, keep: WinClient?, signal: WinSignal) -> WinOpened<C>,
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
    private val renewKeeper: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // Set while the thread opens an invalidated device again, which the stall watch must not count against it.
    private val recovering: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // Set by the stall watch's look when the device was not there, as opposed to there and silent.
    private val absent: MutableStateFlow<Boolean> = MutableStateFlow(false)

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
        var watching: Job? = null // under [lock] while the thread runs

        /** Stream thread: set while a move to another default runs. */
        private var moving: Boolean = false

        override fun run() {
            previous?.join()
            try {
                announced()
                while (!halt.value) {
                    try {
                        pump()
                    } catch (error: DesktopAudioException) {
                        if (halt.value) break
                        if (error.error != DesktopAudioError.DEVICE_LOST) throw error
                        val stalled: Boolean = failure.value === error
                        // A device that is there and silent, or a new default that failed: only a default can take over.
                        if (moving || (stalled && !absent.value)) {
                            if (!moveToDefault()) throw error
                        } else if (!recover(error, halt)) {
                            throw error
                        }
                        moving = false
                        if (stalled) {
                            failure.value = null
                            // A stop that came meanwhile has cancelled the watch it saw; none may follow it.
                            lock.exclusive { if (!halt.value) guard(this@Worker) }
                        }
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

        private fun announced() {
            val device: DesktopDevice = try {
                route.announce()
            } catch (_: DesktopAudioException) {
                null // the system cannot say: nothing to tell
            } ?: return
            if (!halt.value) tellDevice(device)
        }

        private fun pump() {
            failure.value?.let { throw it }
            moveTo.getAndUpdate { null }?.let {
                moving = true
                move(it)
                moving = false
            }
            val opened: WinOpened<C> = current ?: return
            if (renewKeeper.getAndUpdate { false }) opened.renew()
            opened.feed()
            step(opened.client, halt)
            if (!halt.value && failure.value == null && moveTo.value == null) signal.await(opened.client.pollMillis)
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
            return route.open(route.initial, null, signal).also { current = it }.client
        } catch (error: DesktopAudioException) {
            signal.close()
            throw error
        }
    }

    /** Moves what is waiting; returns without blocking. Stream thread only. */
    protected abstract fun step(client: C, halt: StateFlow<Boolean>)

    protected abstract fun report(error: DesktopAudioException)

    protected abstract fun routeChanged(device: DesktopDevice)

    /** Says which device the run is on, with nothing having moved. Stream thread. */
    protected open fun tellDevice(device: DesktopDevice) = routeChanged(device)

    /** The same device was opened again after it was invalidated. Stream thread. */
    protected abstract fun restarted()

    /** Before a run: what arrived while stopped is stale. */
    protected open fun beforeStart(client: C) = Unit

    /** After a client was started. */
    protected open fun afterStart(client: C) = Unit

    private fun moveToDefault(): Boolean {
        val follow: WinFollow = route.follow ?: return false
        val target: WinEndpoint = try {
            follow.defaultId()?.takeIf { it != endpoint.value }?.let(follow.describe)
        } catch (_: DesktopAudioException) {
            null // the system cannot say where else to go: the device stays the lost one
        } ?: return false
        move(target)
        return true
    }

    /**
     * The client was invalidated, or the device was not there when the stall watch looked. While the system still knows
     * the device (its format changed, its driver or the audio service restarted, the machine woke up) it is opened again,
     * a few times since drivers take a while and are not active meanwhile. A stream on the default device takes another
     * default at once when its own device is active or forgotten, and otherwise only after waiting for it a little: the
     * system points the default elsewhere while a driver reloads. Stream thread. Returns `false` when there is nothing to
     * take over.
     */
    private fun recover(error: DesktopAudioException, halt: StateFlow<Boolean>): Boolean {
        // With the audio service gone no device can be asked about, so the attempts are all made.
        val serviceGone: Boolean = error.platformCode == hresult(AUDCLNT_E_SERVICE_NOT_RUNNING) ||
            error.platformCode == hresult(AUDCLNT_E_ENDPOINT_CREATE_FAILED)
        recovering.value = true
        try {
            repeat(REOPEN_ATTEMPTS) { attempt ->
                if (halt.value) return true
                val id: String? = endpoint.value
                val gone: Boolean = id != null && !serviceGone && !known(id)
                if (gone || attempt >= FOLLOW_GRACE_ATTEMPTS || id == null || active(id)) {
                    try {
                        if (moveToDefault()) return true
                    } catch (_: DesktopAudioException) {
                        // The new default is not ready yet.
                    }
                }
                if (gone) return false
                if (reopen()) return true
                signal.await(REOPEN_PAUSE_MILLIS)
            }
            return false
        } finally {
            recovering.value = false
        }
    }

    private fun active(id: String): Boolean = try {
        api.isActive(id)
    } catch (_: DesktopAudioException) {
        false
    }

    private fun known(id: String): Boolean = try {
        api.exists(id)
    } catch (_: DesktopAudioException) {
        false
    }

    private fun reopen(): Boolean {
        val old: WinOpened<C> = current ?: return false
        try {
            swap(old, endpoint.value)
        } catch (_: DesktopAudioException) {
            return false
        }
        restarted()
        return true
    }

    /** Stream thread. @throws DesktopAudioException `DEVICE_LOST` when [target] cannot take over. */
    private fun move(target: WinEndpoint) {
        val old: WinOpened<C> = current ?: return
        swap(old, target.device.id)
        endpoint.value = target.device.id
        routeChanged(target.device)
    }

    /** Puts a started client on [id] in the place of [old]. @throws DesktopAudioException `DEVICE_LOST`. */
    private fun swap(old: WinOpened<C>, id: String?) {
        val fresh: WinOpened<C> = try {
            route.open(id, old.client, signal)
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
        afterStart(fresh.client)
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
            guard(next)
            next.thread.start()
        }
    }

    private fun guard(run: Worker) {
        absent.value = false
        run.watching = watches(::present).watch(progress = { progress.value }, waiting = { !recovering.value }) {
            onStall(run)
        }
    }

    /**
     * Called once a second by the stall watch: whether the device of the stream still serves. A stream that follows the
     * default is told to move when the default is another device now. A system that cannot be asked counts as a lost
     * device: an exception here would end the watch and leave the stream unguarded.
     */
    fun present(): Boolean = if (recovering.value) true else try {
        if (route.keeps) tell { renewKeeper.value = true }
        look().also { absent.value = !it }
    } catch (_: DesktopAudioException) {
        // Nothing says the device is away, only that nothing can be said: that is no reason to open it again.
        absent.value = false
        false
    }

    private fun look(): Boolean {
        val follow: WinFollow = route.follow ?: return endpoint.value?.let(api::isActive) ?: true
        val id: String = follow.defaultId() ?: return false
        if (id == endpoint.value) return api.isActive(id)
        val target: WinEndpoint = follow.describe(id) ?: return false
        tell { moveTo.value = target }
        return true
    }

    /** Leaves a note for the stream thread and wakes it. */
    private fun tell(note: () -> Unit) {
        lock.submit {
            if (!closed) {
                note()
                signal.set()
            }
        }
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
 *
 * With [silenceClock], in the time domain of the packets, the source is one that sends nothing while it is silent: the
 * time it says nothing is handed over as zeros, so that positions stay true to the clock.
 */
internal class WinCaptureStream(
    api: WasapiApi,
    route: WinRoute<WinCaptureClient>,
    watches: Watches,
    private val framesPerBuffer: Int,
    private val counts: Boolean,
    private val sink: DesktopCaptureSink,
    override val deviceSampleRate: Int? = null,
    override val deviceChannelCount: Int? = null,
    private val silenceClock: (() -> Long)? = null,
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

    /** Where in time the last packet ended, and whether the next one follows a reopened client. */
    private var endNanos: Long? = null
    private var reopened: Boolean = false

    private val stream: WinStream<WinCaptureClient> = object : WinStream<WinCaptureClient>(
        "kmptoolkit-win-capture",
        api,
        route,
        watches,
    ) {
        override fun step(client: WinCaptureClient, halt: StateFlow<Boolean>) {
            if (!counts) progress.update { it + 1 }
            var received = false
            client.read { samples, frames, timeNanos, devicePosition, discontinuity ->
                received = true
                if (counts) progress.update { it + 1 }
                if (reopened) reportRestart(timeNanos)
                fillBefore(timeNanos, halt)
                endNanos = (timeNanos ?: endNanos)?.plus(nanosOf(frames.toLong()))
                noteGap(devicePosition, frames, discontinuity)
                deliver(samples, frames, timeNanos, halt)
                !halt.value
            }
            if (!received) silenceClock?.let { fill(it() - FILL_LAG_NANOS, format.sampleRate / framesPerBuffer, halt) }
        }

        // The silence between the last packet and one that starts at [timeNanos].
        private fun fillBefore(timeNanos: Long?, halt: StateFlow<Boolean>) {
            val end: Long = endNanos ?: return
            if (silenceClock == null || timeNanos == null || timeNanos - end <= FILL_JITTER_NANOS) return
            fill(timeNanos, 0, halt)
        }

        // Zeros from where the sound ended up to [until], if that is at least [least] frames (a block when waiting).
        private fun fill(until: Long, least: Int, halt: StateFlow<Boolean>) {
            val end: Long = endNanos ?: return
            var missing: Long = (until - end) * format.sampleRate / NANOS_PER_SECOND
            if (missing <= 0 || (least > 0 && missing < framesPerBuffer)) return
            var done: Long = 0
            endNanos = end + nanosOf(missing)
            val zeros: MemorySegment = MemorySegment.ofArray(FloatArray(framesPerBuffer * format.channelCount))
            while (missing > 0 && !halt.value) {
                val frames: Int = minOf(missing, framesPerBuffer.toLong()).toInt()
                deliver(zeros, frames, end + nanosOf(done), halt)
                done += frames
                missing -= frames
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

        override fun restarted() {
            // What came from the old client goes out as it is: the gap belongs after it, not inside a block.
            if (buffered > 0) {
                val time: Long? = endNanos?.minus(nanosOf(buffered.toLong()))
                val frames: Int = buffered
                buffered = 0
                val lost: Long = gap
                gap = 0
                sink.onAudio(block, frames, time, lost)
            }
            expectedPosition = null
            reopened = true
        }

        // The gap is known only from the capture time of the first packet of the new client.
        private fun reportRestart(timeNanos: Long?) {
            reopened = false
            val end: Long? = endNanos
            // A source filled with silence has the gap in its zeros already.
            val told: Boolean = silenceClock != null || end == null || timeNanos == null
            val missing: Long = if (told) 0L else maxOf(0L, timeNanos - end)
            sink.onRestarted(missing * format.sampleRate / NANOS_PER_SECOND)
        }

        override fun beforeStart(client: WinCaptureClient) {
            client.reset()
            buffered = 0
            gap = 0
            expectedPosition = null
            endNanos = silenceClock?.invoke()
            reopened = false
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

        // Nothing moved, so what is queued still counts as waiting.
        override fun tellDevice(device: DesktopDevice) = source.onRouteChanged(device)

        override fun restarted() {
            publish(handed)
            source.onRestarted(0)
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
