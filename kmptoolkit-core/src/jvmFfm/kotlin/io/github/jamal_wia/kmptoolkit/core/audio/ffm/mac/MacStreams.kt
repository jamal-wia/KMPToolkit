package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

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
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.GapLog
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.SampleRing
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The ring between the IO procedure and the stream thread holds this much sound. */
private const val RING_SECONDS_PART: Int = 2

/** A render stream keeps this many blocks ahead of the device. */
private const val RENDER_BLOCKS: Int = 3

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

/** Makes the stall watch of one stream, which asks [present] whether its device still serves. */
internal typealias Watches = (present: () -> Boolean) -> DesktopStallWatch

/** Which device a stream follows and how to open it again; [deviceId] `null` is the default, which may move. */
internal class Route(
    /** The default device now, with its description, when the stream follows it; `null` otherwise. */
    val follow: (() -> MacDevice?)?,
    val initial: Int,
    val open: (device: Int, io: MacIo) -> MacUnit,
    /** Whether a unit no longer fits, though its device is the same: the voice unit's output moved. */
    val stale: (MacUnit) -> Boolean = { false },
    /** Whether the old unit has to be gone before a new one is opened. */
    val exclusive: Boolean = false,
)

/** How a run was ended: a stop made outside its callbacks still gets what the run holds. */
private enum class Halt { OUTSIDE, OWN }

/**
 * Lifecycle of a stream whose sound moves in a system IO procedure. A thread of its own delivers to the caller, one per
 * run from [start] to [stop]; the IO procedure only copies to or from [ring] and wakes it.
 */
internal abstract class MacStream(
    private val name: String,
    private val api: CoreAudioApi,
    private val route: Route,
    private val watches: Watches?,
) {
    private val lock: StateMachineLock = StateMachineLock()

    /** Grows with every IO cycle: what the stall watch counts. */
    // low-level-sync: native-callback - written by the real-time IO thread
    private val cycles: AtomicLong = AtomicLong()

    private val io = object : MacIo {
        override fun process(samples: MemorySegment, frames: Int, hostTimeNanos: Long) {
            cycles.incrementAndGet()
            onIo(samples, frames, hostTimeNanos)
            wake()
        }

        override fun lost(frames: Int) {
            cycles.incrementAndGet()
            onLost(frames)
            wake()
        }
    }

    // Guarded by [lock].
    private var unit: MacUnit? = null
    private var device: Int = route.initial
    private var kind: DesktopDeviceKind? = null
    private var worker: Worker? = null
    private var closed: Boolean = false

    private inner class Worker(private val previous: Worker?) : Runnable {
        /** `null` while the run goes on. */
        val halt: MutableStateFlow<Halt?> = MutableStateFlow(null)
        val halted: Boolean get() = halt.value != null
        val failure: MutableStateFlow<DesktopAudioException?> = MutableStateFlow(null)
        val moved: MutableStateFlow<DesktopDevice?> = MutableStateFlow(null)
        val thread: Thread = Thread(this, name).apply { isDaemon = true }
        var watching: Job? = null

        override fun run() {
            previous?.join()
            try {
                onRun()
                while (!halted) {
                    failure.value?.let { error ->
                        finish(this)
                        died()
                        report(error)
                        return
                    }
                    moved.getAndUpdateNull()?.let { routeChanged(it) }
                    // low-level-sync: blocking-thread - the IO thread must not block, so it wakes this thread by unpark
                    if (!halted && !step()) LockSupport.park(this)
                }
                if (halt.value == Halt.OUTSIDE) onHalted()
            } catch (error: Exception) {
                if (!halted) {
                    finish(this)
                    died()
                    report(DesktopAudioException(DesktopAudioError.FAILED, error))
                }
            } finally {
                watching?.cancel()
            }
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

    private fun <T : Any> MutableStateFlow<T?>.getAndUpdateNull(): T? {
        val current: T = value ?: return null
        return if (compareAndSet(current, null)) current else null
    }

    /** Opens the device; called once, by the factory. @throws DesktopAudioException when it cannot. */
    fun prepare(): MacUnit = route.open(device, io).also { opened -> lock.submit { unit = opened } }

    /** Copies between [samples] and the ring. Real-time thread. */
    protected abstract fun onIo(samples: MemorySegment, frames: Int, hostTimeNanos: Long)

    /** A cycle of [frames] frames that never reached the unit's buffer. Real-time thread. */
    protected open fun onLost(frames: Int) = Unit

    /** Delivers or produces one block; `false` when there is nothing to do until the next IO cycle. */
    protected abstract fun step(): Boolean

    protected abstract fun report(error: DesktopAudioException)

    protected abstract fun routeChanged(device: DesktopDevice)

    /** The run ended on a failure; no lock is held. */
    protected open fun died() = Unit

    /** First call of a run, on its thread, after the run before has ended. */
    protected open fun onRun() = Unit

    /** Last call of a run that was stopped from outside, on its thread. */
    protected open fun onHalted() = Unit

    /** Before a run: what arrived while stopped is stale. */
    protected open fun beforeStart() = Unit

    /** After the system accepted the start. */
    protected open fun afterStart(unit: MacUnit) = Unit

    private fun wake() {
        // low-level-sync: native-callback - unpark never blocks; a spurious wake only repeats one look
        LockSupport.unpark(currentThread.value)
    }

    /** Read by the real-time thread: reading a cell takes no lock, and only other threads write it. */
    private val currentThread: MutableStateFlow<Thread?> = MutableStateFlow(null)

    fun start() {
        lock.exclusive {
            val last: Worker? = worker
            if (closed || (last != null && !last.halted && last.failure.value == null)) return@exclusive
            // Gone when it could not be opened again.
            val opened: MacUnit = unit ?: throw DesktopAudioException(DesktopAudioError.FAILED)
            beforeStart()
            val next = Worker(last)
            currentThread.value = next.thread
            val status: Int = opened.start()
            if (status != 0) {
                throw DesktopAudioException(DesktopAudioError.FAILED, platformCode = status.toLong())
            }
            worker = next
            kind = api.describe(device)?.device?.kind
            afterStart(opened)
            next.watching = watches?.invoke(::present)?.watch(progress = { cycles.get() }) { onStall(next) }
            next.thread.start()
        }
    }

    /**
     * Called once a second by the stall watch: whether the device of the stream still serves. A stream that follows the
     * default is moved here when the default is another device now.
     */
    fun present(): Boolean {
        val follow: (() -> MacDevice?)? = route.follow
        val now: MacDevice? = if (follow == null) null else follow() ?: return false
        return lock.exclusive {
            if (now != null && now.handle != device) {
                moveTo(now)
            } else {
                now?.let { noteKind(it.device) }
                api.isAlive(device) && refresh()
            }
        }
    }

    /** Lock held. */
    private fun refresh(): Boolean {
        val current: MacUnit = unit ?: return true
        return !route.stale(current) || swap(device)
    }

    /** Whether it was started and has neither been stopped nor died. */
    val running: Boolean get() = lock.exclusive { live() != null }

    /** Lock held. */
    private fun live(): Worker? = worker?.takeIf { !it.halted && it.failure.value == null }

    /** Lock held. `false` when the new default cannot take over, which loses the stream. */
    private fun moveTo(target: MacDevice): Boolean {
        val running: Worker = live() ?: return true
        if (!swap(target.handle)) return false
        kind = target.device.kind
        running.moved.value = target.device
        wake()
        return true
    }

    /**
     * Lock held. The same device can become another kind of output: on Intel Macs headphones plugged into the jack are
     * a data source of the built-in device, so nothing moves when they are taken out.
     */
    private fun noteKind(current: DesktopDevice) {
        if (current.kind == kind) return
        kind = current.kind
        val running: Worker = live() ?: return
        running.moved.value = current
        wake()
    }

    /** Opens the unit again on the same device, for a route that opens differently now. */
    fun reopen() {
        lock.exclusive {
            if (closed || swap(device)) return@exclusive
            val run: Worker = live() ?: return@exclusive
            unit?.stop()
            run.failure.value = DesktopAudioException(DesktopAudioError.DEVICE_LOST)
            wake()
        }
    }

    /** Lock held. Puts a new unit on [target] in place of the current one, started when the stream runs. */
    private fun swap(target: Int): Boolean {
        val old: MacUnit = unit ?: return true
        val rate: Int = old.sampleRate
        val channels: Int = old.channelCount
        if (route.exclusive) {
            old.stop()
            old.dispose()
            unit = null
        }
        val fresh: MacUnit = try {
            route.open(target, io)
        } catch (_: Exception) {
            return false
        }
        if (!route.exclusive) old.stop()
        if (fresh.sampleRate != rate || fresh.channelCount != channels || (live() != null && fresh.start() != 0)) {
            fresh.dispose()
            return false
        }
        if (!route.exclusive) old.dispose()
        unit = fresh
        device = target
        afterStart(fresh)
        return true
    }

    private fun onStall(run: Worker) {
        lock.exclusive {
            if (worker !== run || run.halted) return@exclusive
            unit?.stop()
            run.failure.value = DesktopAudioException(DesktopAudioError.DEVICE_LOST)
            wake()
        }
    }

    /** A run that died is no longer running, so that start() tries again. */
    private fun finish(run: Worker) {
        lock.submit {
            if (worker === run) {
                run.halt.compareAndSet(null, Halt.OWN)
                unit?.stop()
            }
        }
    }

    fun stop() {
        val run: Worker? = lock.exclusive { halt() }
        run?.join()
    }

    fun close() {
        val run: Worker? = lock.exclusive {
            val stopped: Worker? = halt()
            if (!closed) {
                closed = true
                unit?.dispose()
                unit = null
            }
            stopped
        }
        run?.join()
    }

    /** Lock held. Returns the latest run, so every stop and close waits for it. */
    private fun halt(): Worker? {
        val run: Worker = worker ?: return null
        val halt: Halt = if (Thread.currentThread() === run.thread) Halt.OWN else Halt.OUTSIDE
        if (run.halt.compareAndSet(null, halt)) {
            run.watching?.cancel()
            unit?.stop()
            // low-level-sync: blocking-thread - the thread may be parked for an IO cycle that will not come
            LockSupport.unpark(run.thread)
        }
        return run
    }
}

/** A capture: the IO procedure fills the ring, the thread hands blocks of [framesPerBuffer] to [sink]. */
internal class MacCaptureStream(
    api: CoreAudioApi,
    route: Route,
    watches: Watches?,
    private val framesPerBuffer: Int,
    private val sink: DesktopCaptureSink,
    private val pair: VoicePair? = null,
    deviceSampleRate: Int? = null,
    override val deviceChannelCount: Int? = null,
    /** The rate to deliver, when the unit runs at another one; the unit's own when `null`. */
    private val outputRate: Int? = null,
) : DesktopCaptureStream {

    override var deviceSampleRate: Int? = deviceSampleRate
        private set

    /** The rate the unit and the ring run at. */
    private var inputRate: Int = 0

    private var converting: Converting? = null

    private lateinit var ring: SampleRing
    private lateinit var block: FloatArray

    override lateinit var format: DesktopStreamFormat
        private set

    private val readBack: MutableStateFlow<Map<DesktopVoiceFeature, Boolean>> = MutableStateFlow(emptyMap())
    override val applied: StateFlow<Map<DesktopVoiceFeature, Boolean>> = readBack.asStateFlow()

    /** Frames of this run that never reached the ring. */
    // low-level-sync: native-callback - counted by the real-time thread
    private val dropped: AtomicLong = AtomicLong()

    /** Of [dropped], those not yet noted in [gaps]: a gap is noted when sound follows it. */
    // low-level-sync: native-callback - as for dropped
    private val unnoted: AtomicLong = AtomicLong()

    private val gaps: GapLog = GapLog()

    /** Host time of frame 0, from the latest IO cycle; [Long.MIN_VALUE] until one told. */
    // low-level-sync: native-callback - written by the real-time thread
    private val anchorNanos: AtomicLong = AtomicLong(Long.MIN_VALUE)

    /** Host time where the latest IO cycle ended, on this unit or the one before; [NO_HOST_TIME] until one told. */
    // low-level-sync: native-callback - as for anchorNanos
    private val endNanos: AtomicLong = AtomicLong(NO_HOST_TIME)

    /** Dropped frames that lie before the ring position being read. Stream thread only. */
    private var passed: Long = 0

    private val api: CoreAudioApi = api

    private val stream: MacStream = object : MacStream("kmptoolkit-mac-capture", api, route, watches) {
        override fun onRun() {
            converting?.reset()
        }

        override fun onHalted() {
            converting?.flush()
        }

        override fun onLost(frames: Int) {
            count(frames.toLong())
            advance(frames)
        }

        override fun onIo(samples: MemorySegment, frames: Int, hostTimeNanos: Long) {
            val channels: Int = format.channelCount
            if (hostTimeNanos == NO_HOST_TIME) {
                advance(frames)
            } else {
                // A hole in the host time is sound that never came: an overload, or a unit opened again.
                val end: Long = endNanos.get()
                val hole: Long = hostTimeNanos - end
                if (end != NO_HOST_TIME && hole > nanosOf(frames.toLong())) count(framesIn(hole))
                endNanos.set(hostTimeNanos + nanosOf(frames.toLong()))
                anchorNanos.set(hostTimeNanos - nanosOf(ring.written / channels + dropped.get()))
            }
            val length: Int = frames * channels
            if (length > ring.space) {
                count(frames.toLong())
                return
            }
            // Noted before the write, so the reader knows of the gap no later than it sees what follows it.
            val missing: Long = unnoted.get()
            if (missing > 0 && gaps.add(ring.written, missing)) unnoted.set(0)
            ring.write(samples, length)
        }

        override fun step(): Boolean {
            if (ring.available < block.size) return false
            val start: Long = ring.consumed
            ring.read(block, block.size)
            var gap = 0L
            // A gap inside the block is told with it, but moves the time of the next one only.
            var within = 0L
            gaps.take(start + block.size) { position, frames ->
                gap += frames
                if (position <= start) passed += frames else within += frames
            }
            val anchor: Long = anchorNanos.get()
            val first: Long = start / format.channelCount + passed
            passed += within
            val time: Long? = if (anchor == Long.MIN_VALUE) null else anchor + nanosOf(first)
            val converter: Converting? = converting
            if (converter == null) {
                sink.onAudio(block, framesPerBuffer, time, gap)
            } else {
                converter.deliver(block, framesPerBuffer, time, gap)
            }
            return true
        }

        override fun report(error: DesktopAudioException) = sink.onError(error)

        override fun died() {
            pair?.captureChanged(this)
        }

        override fun routeChanged(device: DesktopDevice) = sink.onRouteChanged(device)

        override fun beforeStart() {
            ring.discard()
            anchorNanos.set(Long.MIN_VALUE)
            endNanos.set(NO_HOST_TIME)
            gaps.clear()
            dropped.set(0)
            unnoted.set(0)
            passed = 0
        }

        override fun afterStart(unit: MacUnit) {
            readBack.value = unit.applied()
        }
    }

    /**
     * The converter of a capture and where its output stands. The converter holds some input back, so what comes out
     * is older than the block that went in by what it holds. Stream thread only, and [dispose] after it has ended.
     */
    private inner class Converting(
        private val converter: MacRateConverter,
        private val from: Int,
        private val to: Int,
        private val channels: Int,
    ) {
        private var fed: Long = 0
        private var produced: Long = 0

        /** Frames of gaps at the input rate: their converted total is rounded, not each gap. */
        private var gapFrames: Long = 0

        /** Gap frames at the delivered rate not told yet. */
        private var gap: Long = 0

        /** The capture time of the next frame to come out. */
        private var next: Long? = null

        fun deliver(samples: FloatArray, frames: Int, time: Long?, platformGapFrames: Long) {
            val held: Long = fed * NANOS_PER_SECOND / from - produced * NANOS_PER_SECOND / to
            next = time?.minus(held)
            gap += (gapFrames + platformGapFrames) * to / from - gapFrames * to / from
            gapFrames += platformGapFrames
            val converted: FloatArray = converter.convert(samples, frames)
            fed += frames
            tell(converted)
        }

        fun flush() = tell(converter.flush())

        private fun tell(converted: FloatArray) {
            val frames: Int = converted.size / channels
            if (frames == 0) return
            val time: Long? = next
            val missing: Long = gap
            gap = 0
            produced += frames
            next = time?.plus(frames * NANOS_PER_SECOND / to)
            sink.onAudio(converted, frames, time, missing)
        }

        fun reset() {
            fed = 0
            produced = 0
            gapFrames = 0
            gap = 0
            next = null
            converter.reset()
        }

        fun dispose() = converter.dispose()
    }

    private fun nanosOf(frames: Long): Long = frames * NANOS_PER_SECOND / inputRate

    /** The nearest whole number of frames. */
    private fun framesIn(nanos: Long): Long = (nanos * inputRate + NANOS_PER_SECOND / 2) / NANOS_PER_SECOND

    private fun count(lost: Long) {
        dropped.addAndGet(lost)
        unnoted.addAndGet(lost)
    }

    private fun advance(frames: Int) {
        val end: Long = endNanos.get()
        if (end != NO_HOST_TIME) endNanos.set(end + nanosOf(frames.toLong()))
    }

    /** @throws DesktopAudioException when the device cannot be opened. */
    fun open(): MacCaptureStream {
        val unit: MacUnit = stream.prepare()
        inputRate = unit.sampleRate
        val delivered: Int = outputRate ?: unit.sampleRate
        if (delivered != unit.sampleRate) {
            val converter: MacRateConverter = try {
                api.createRateConverter(unit.sampleRate, delivered, unit.channelCount)
            } catch (error: DesktopAudioException) {
                stream.close()
                throw error
            }
            converting = Converting(converter, unit.sampleRate, delivered, unit.channelCount)
            if (deviceSampleRate == null) deviceSampleRate = unit.sampleRate
        }
        format = DesktopStreamFormat(delivered, unit.channelCount, DesktopSampleFormat.FLOAT32)
        block = FloatArray(framesPerBuffer * unit.channelCount)
        ring = SampleRing(maxOf(unit.sampleRate / RING_SECONDS_PART * unit.channelCount, block.size * 4))
        readBack.value = unit.applied()
        pair?.captureOpened(stream)
        return this
    }

    override fun start() {
        stream.start()
        pair?.captureChanged(stream)
    }

    override fun stop() {
        stream.stop()
        pair?.captureChanged(stream)
    }

    override fun close() {
        // The playback leaves the voice unit before the unit goes.
        stop()
        pair?.captureClosed(stream)
        stream.close()
        converting?.dispose()
        converting = null
    }
}

/**
 * A playback: the thread keeps a few blocks of [source] in the ring, the IO procedure takes them and plays silence when
 * there are none. [DesktopRenderStream.playedFrames] is what the IO procedure has taken.
 */
internal class MacRenderStream(
    api: CoreAudioApi,
    route: Route,
    watches: Watches?,
    private val framesPerBuffer: Int,
    private val source: DesktopRenderSource,
    private val pair: VoicePair? = null,
) : DesktopRenderStream {

    private lateinit var ring: SampleRing
    private lateinit var block: FloatArray
    private lateinit var silence: FloatArray

    /** How many samples the thread keeps ahead of the device. */
    private var ahead: Int = 0

    override lateinit var format: DesktopStreamFormat
        private set

    override var latencyFrames: Long = 0L
        private set

    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)
    override val playedFrames: StateFlow<Long> = played.asStateFlow()

    /** Bumped by [flush]: a block read before it must not be played after it. */
    private val flushes: MutableStateFlow<Int> = MutableStateFlow(0)

    private val stream: MacStream = object : MacStream("kmptoolkit-mac-render", api, route, watches) {
        override fun onIo(samples: MemorySegment, frames: Int, hostTimeNanos: Long) {
            val wanted: Int = frames * format.channelCount
            var done: Int = ring.read(samples, wanted)
            while (done < wanted) {
                val length: Int = minOf(wanted - done, silence.size)
                MemorySegment.copy(
                    silence, 0, samples, ValueLayout.JAVA_FLOAT_UNALIGNED, done.toLong() * Float.SIZE_BYTES, length,
                )
                done += length
            }
        }

        override fun step(): Boolean {
            publish()
            if (ring.available >= ahead || ring.space < block.size) return false
            val flush: Int = flushes.value
            val given: Int = source.read(block, framesPerBuffer).coerceIn(0, framesPerBuffer)
            block.fill(0f, given * format.channelCount, block.size)
            // Flushed while it was read: not to be played. A flush can also land between the look and the write.
            if (flush == flushes.value) ring.write(block, block.size)
            if (flush != flushes.value) ring.discard()
            return true
        }

        override fun report(error: DesktopAudioException) = source.onError(error)

        override fun routeChanged(device: DesktopDevice) = source.onRouteChanged(device)

        override fun afterStart(unit: MacUnit) {
            latencyFrames = unit.latencyFrames
        }
    }

    private fun publish() {
        val reached: Long = ring.consumed / format.channelCount
        played.update { maxOf(it, reached) }
    }

    /** @throws DesktopAudioException when the device cannot be opened. */
    fun open(): MacRenderStream {
        val unit: MacUnit = stream.prepare()
        format = DesktopStreamFormat(unit.sampleRate, unit.channelCount, DesktopSampleFormat.FLOAT32)
        block = FloatArray(framesPerBuffer * unit.channelCount)
        silence = FloatArray(block.size)
        // At least two IO cycles of the device, or a small block leaves part of every cycle silent.
        ahead = maxOf(block.size * RENDER_BLOCKS, 2 * unit.ioFrames * unit.channelCount)
        ring = SampleRing(ahead + block.size)
        latencyFrames = unit.latencyFrames
        pair?.renderOpened(stream, unit.sampleRate, unit.channelCount)
        return this
    }

    override fun start() = stream.start()

    override fun stop() = stream.stop()

    override fun flush() {
        flushes.update { it + 1 }
        ring.discard()
        publish()
    }

    override fun close() {
        stream.close()
        pair?.renderClosed(stream)
    }
}
