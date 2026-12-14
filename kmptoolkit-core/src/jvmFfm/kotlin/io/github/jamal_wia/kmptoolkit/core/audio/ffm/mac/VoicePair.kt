package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow

/** What the voice-processing unit plays, and so cancels from its input: [io] fills each cycle of its element 0. */
internal class MacEcho(val sampleRate: Int, val channelCount: Int, val io: MacIo)

/**
 * The voice-processing unit cancels only what it plays itself. This pairs the voice capture of the process with its
 * voice-communication playback: while the capture runs, the playback's IO procedure feeds the unit's output; otherwise
 * it has a unit of its own. One capture and one playback are paired, the first of each.
 */
internal class VoicePair {
    private val lock: StateMachineLock = StateMachineLock()
    private val slot: EchoSlot = EchoSlot()

    // Guarded by [lock].
    private var capture: MacStream? = null
    private var render: MacStream? = null

    // Read while a stream opens a unit, under the stream's own lock, where [lock] must not be taken.
    private val renderFormat: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null)
    private val voiceUnit: MutableStateFlow<Voice?> = MutableStateFlow(null)
    private val running: MutableStateFlow<Boolean> = MutableStateFlow(false)

    private class Voice(val format: Pair<Int, Int>, val unit: MacUnit)

    val hasCapture: Boolean get() = lock.exclusive { capture != null }
    val hasRender: Boolean get() = lock.exclusive { render != null }

    /** The echo to open the voice unit with: in the playback's format when there is one, else in the capture's. */
    fun echo(sampleRate: Int, channelCount: Int): MacEcho {
        val (rate: Int, channels: Int) = renderFormat.value ?: (sampleRate to channelCount)
        return MacEcho(rate, channels, slot)
    }

    fun opened(echo: MacEcho, unit: MacUnit) {
        voiceUnit.value = Voice(echo.sampleRate to echo.channelCount, unit)
    }

    /** The playback as part of the running voice unit, fed by [io]; `null` when it cannot be that now. */
    fun attached(sampleRate: Int, channelCount: Int, io: MacIo): MacUnit? {
        val voice: Voice = voiceUnit.value ?: return null
        if (!running.value || voice.format != (sampleRate to channelCount)) return null
        val unit: MacUnit = voice.unit
        return Attached(io, sampleRate, channelCount, unit.echoLatencyFrames, unit.echoIoFrames)
    }

    fun captureOpened(stream: MacStream) = lock.exclusive { capture = stream }

    /** The capture started, stopped or died. */
    fun captureChanged(stream: MacStream) = lock.exclusive {
        if (capture === stream) follow(stream.running)
    }

    fun captureClosed(stream: MacStream) = lock.exclusive {
        if (capture === stream) {
            follow(false)
            capture = null
            voiceUnit.value = null
        }
    }

    private fun follow(now: Boolean) {
        if (running.value == now) return
        running.value = now
        render?.reopen()
    }

    fun renderOpened(stream: MacStream, sampleRate: Int, channelCount: Int) = lock.exclusive {
        if (render != null) return@exclusive
        render = stream
        renderFormat.value = sampleRate to channelCount
        val voice: Voice = voiceUnit.value ?: return@exclusive
        // The unit's output was set up for another format.
        if (voice.format != renderFormat.value) capture?.reopen()
        if (running.value) stream.reopen()
    }

    fun renderClosed(stream: MacStream) = lock.exclusive {
        if (render === stream) {
            render = null
            renderFormat.value = null
        }
    }

    /** A playback that is one side of the voice unit: starting it connects its IO procedure. */
    private inner class Attached(
        private val io: MacIo,
        override val sampleRate: Int,
        override val channelCount: Int,
        override val latencyFrames: Long,
        override val ioFrames: Int,
    ) : MacUnit {
        private var connected: Boolean = false

        override fun start(): Int {
            slot.connect(io)
            connected = true
            return 0
        }

        override fun stop() {
            // Only what this unit connected: another unit of the same stream may hold the slot by now.
            if (connected) slot.disconnect(io)
            connected = false
        }

        override fun dispose() = stop()
    }

}

/** The IO procedure of the voice unit's output: silence until a playback is connected. */
internal class EchoSlot : MacIo {
    // low-level-sync: native-callback - read by the real-time thread, which must not block
    private val connected: AtomicReference<MacIo?> = AtomicReference()

    // low-level-sync: native-callback - cycles inside the connected procedure
    private val inside: AtomicInteger = AtomicInteger()

    fun connect(io: MacIo) = connected.set(io)

    /** When it returns, [io] is not running and will not be called again. */
    fun disconnect(io: MacIo) {
        connected.compareAndSet(io, null)
        // low-level-sync: native-callback - at most the rest of one IO cycle
        while (inside.get() > 0) Thread.onSpinWait()
    }

    override fun process(samples: MemorySegment, frames: Int, hostTimeNanos: Long) {
        inside.incrementAndGet()
        try {
            val io: MacIo? = connected.get()
            if (io == null) samples.fill(0) else io.process(samples, frames, hostTimeNanos)
        } finally {
            inside.decrementAndGet()
        }
    }
}
