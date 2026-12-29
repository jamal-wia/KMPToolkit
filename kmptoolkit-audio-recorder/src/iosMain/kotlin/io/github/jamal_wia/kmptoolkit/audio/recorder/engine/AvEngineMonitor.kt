@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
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

private const val MONITOR_IO_BUFFER_SECONDS: Double = 0.005

/** The input wired through a gain node into the shared engine's mixer. Created and closed on the engine queue. */
internal interface MonitorNode {
    fun setMuted(muted: Boolean)

    /** Idempotent, never throws. */
    fun close()
}

/** The platform calls of monitoring. */
internal interface IosMonitorPlatform {
    /** Whether the current output is something only the user hears. */
    fun headphonesConnected(): Boolean

    /** @throws io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException when there is no usable input. */
    fun createNode(engine: AudioEngineInstance, gain: Float): MonitorNode
}

/**
 * Lets the user hear the microphone while recording: the platform plays the input itself, so the latency is the
 * hardware's and nothing goes through the recorder.
 *
 * With [managesAudioSession] `false` no session hold is taken and the app's own category must allow recording.
 *
 * [start] and [stop] come from one caller at a time.
 */
internal class AvEngineMonitor(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosMonitorPlatform,
    private val managesAudioSession: Boolean,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : MonitorPort {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var node: MonitorNode? = null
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

    override fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit): Support {
        stop()
        val support: Support = support(monitoring, format)
        if (support != Support.Supported) return support
        return try {
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { event: AudioSessionEvent ->
                    if (event !is AudioSessionEvent.RouteChanged) return@collect
                    // Feeding the speaker would loop back into the microphone.
                    val mute: Boolean = monitoring.requireHeadphones && !platform.headphonesConnected()
                    val lost: Boolean = lock.exclusive {
                        val before: Boolean = muted
                        muted = mute
                        node?.setMuted(mute)
                        mute && !before
                    }
                    if (lost) onLost()
                }
            }
            if (managesAudioSession) {
                hold = session.acquire(
                    AudioSessionNeed(
                        input = false,
                        mode = AudioSessionMode.DEFAULT,
                        owner = "audio-recorder-monitor",
                        // The system's usual cycle of some 23 ms each way is heard as an echo of oneself.
                        preferredIoBufferSeconds = MONITOR_IO_BUFFER_SECONDS,
                        // Monitoring alone stops the music of other apps too; they get it back.
                        interruptsOthers = true,
                    ),
                )
            }
            val attached: AudioEngineLease = host.attach(Client(monitoring, onLost))
            lease = attached
            attached.start()
            Support.Supported
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            stop()
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        }
    }

    /** The input is wired to the output by the platform; there is nothing to feed. */
    override fun write(samples: FloatArray, offset: Int, frames: Int) = Unit

    override fun stop() {
        observer?.cancel()
        observer = null
        lock.exclusive { muted = false }
        val _ = runCatching { lease?.release() }
        lease = null
        hold?.release()
        hold = null
    }

    private inner class Client(
        private val monitoring: Monitoring,
        private val onLost: () -> Unit,
    ) : AudioEngineClient {

        override val kind: AudioEngineClientKind = AudioEngineClientKind.MONITOR

        override fun onAttach(engine: AudioEngineInstance) {
            val created: MonitorNode = platform.createNode(engine, monitoring.gain)
            lock.exclusive {
                node = created
                if (muted) created.setMuted(true)
            }
        }

        override fun onDetach(engine: AudioEngineInstance) {
            drop()
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            drop()
            onAttach(engine)
        }

        override fun onEngineFailed(error: Throwable) {
            drop()
            onLost()
        }

        private fun drop() {
            val old: MonitorNode? = lock.exclusive { node.also { node = null } }
            old?.close()
        }
    }
}
