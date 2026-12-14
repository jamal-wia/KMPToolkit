@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClient
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClientKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineLease
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Blocks queued for playback beyond this are dropped: late monitoring is worse than a gap. */
private const val MAX_QUEUED_BLOCKS: Int = 4

/** One player node of the shared engine. Created and closed on the engine queue. */
internal interface MonitorNode {
    /** Queues interleaved Float32 frames; [onPlayed] runs once they are consumed or dropped. */
    fun schedule(samples: FloatArray, offset: Int, frames: Int, onPlayed: () -> Unit)

    /** Starts playing after the engine is running. */
    fun play()

    /** Idempotent, never throws. */
    fun close()
}

/** The platform calls of monitoring. */
internal interface IosMonitorPlatform {
    /** Whether the current output is something only the user hears. */
    fun headphonesConnected(): Boolean

    fun createNode(engine: AudioEngineInstance, format: PcmFormat, gain: Float): MonitorNode
}

/**
 * Plays the captured microphone back through the shared engine.
 *
 * [start] and [stop] come from one caller at a time; [write] comes from the delivering thread.
 */
internal class AvEngineMonitor(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosMonitorPlatform,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : MonitorPort {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var node: MonitorNode? = null
    private var queued: Int = 0
    private var muted: Boolean = false

    private var hold: AudioSessionHold? = null
    private var lease: AudioEngineLease? = null
    private var observer: Job? = null

    override fun support(monitoring: Monitoring, format: PcmFormat): Support =
        if (monitoring.requireHeadphones && !platform.headphonesConnected()) {
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        } else {
            Support.Supported
        }

    override fun start(monitoring: Monitoring, format: PcmFormat): Support {
        stop()
        val support: Support = support(monitoring, format)
        if (support != Support.Supported) return support
        return try {
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { event: AudioSessionEvent ->
                    if (event !is AudioSessionEvent.RouteChanged) return@collect
                    // Feeding the speaker would loop back into the microphone.
                    val mute: Boolean = monitoring.requireHeadphones && !platform.headphonesConnected()
                    lock.exclusive { muted = mute }
                }
            }
            hold = session.acquire(
                AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = "audio-recorder-monitor"),
            )
            val attached: AudioEngineLease = host.attach(Client(monitoring, format))
            lease = attached
            attached.start()
            lock.exclusive { node?.play() }
            Support.Supported
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            stop()
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        }
    }

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        lock.exclusive {
            val target: MonitorNode = node ?: return@exclusive
            if (muted || frames <= 0 || queued >= MAX_QUEUED_BLOCKS) return@exclusive
            queued++
            // The completion arrives on a platform thread and may come from inside schedule.
            target.schedule(samples, offset, frames) { lock.submit { queued-- } }
        }
    }

    override fun stop() {
        observer?.cancel()
        observer = null
        lock.exclusive {
            muted = false
            queued = 0
        }
        runCatching { lease?.release() }
        lease = null
        hold?.release()
        hold = null
    }

    private inner class Client(
        private val monitoring: Monitoring,
        private val format: PcmFormat,
    ) : AudioEngineClient {

        override val kind: AudioEngineClientKind = AudioEngineClientKind.MONITOR

        override fun onAttach(engine: AudioEngineInstance) {
            val created: MonitorNode = platform.createNode(engine, format, monitoring.gain)
            lock.exclusive { node = created }
        }

        override fun onDetach(engine: AudioEngineInstance) {
            drop()
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            drop()
            onAttach(engine)
            // A node may only play on a running engine, and the host restarts it only after every client was told.
            lease?.start()
            lock.exclusive { node?.play() }
        }

        override fun onEngineFailed(error: Throwable) {
            drop()
        }

        private fun drop() {
            val old: MonitorNode? = lock.exclusive {
                queued = 0
                node.also { node = null }
            }
            old?.close()
        }
    }
}
