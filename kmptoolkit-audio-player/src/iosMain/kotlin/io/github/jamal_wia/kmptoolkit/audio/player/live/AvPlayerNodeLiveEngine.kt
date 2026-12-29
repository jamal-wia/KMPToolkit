@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClient
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClientKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineLease
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.ceil

/** Buffers kept queued ahead of what is being heard, each of [BUFFERS_PER_SECOND]th of a second. */
private const val QUEUED_BUFFERS: Int = 3
private const val BUFFERS_PER_SECOND: Int = 50

/** Three seconds: more than any output's delay, AirPlay's included. */
private const val MAX_QUEUED_BUFFERS: Int = 150

/** One player node of the shared engine. Created and closed on the engine queue. */
internal interface LiveNode {
    /** Queues interleaved Float32 frames; [onPlayed] runs once they were heard or dropped. */
    fun schedule(samples: FloatArray, frames: Int, onPlayed: () -> Unit)
    fun play()
    fun pause()

    /** Drops everything queued. */
    fun stop()

    /** Idempotent, never throws. */
    fun close()
}

/** The platform calls of the live output. */
internal interface IosLivePlatform {
    fun createNode(engine: AudioEngineInstance, format: LiveAudioFormat, volume: Float): LiveNode
    fun outputRoute(): AudioOutputKind

    /** Whether the device has an earpiece: a phone does, a tablet does not. */
    fun hasEarpiece(): Boolean

    /** Seconds between a buffer's rendering and its being heard. */
    fun outputDelaySeconds(): Double = 0.0
}

/**
 * Live output on a player node of the suite's shared `AVAudioEngine`, which is what lets voice processing cancel its
 * echo next to a capture.
 *
 * With [managesAudioSession] `false` no session hold is taken and the app's own category must allow playback; what is
 * asked of the audio of other apps is then the app's too, and only null is taken.
 *
 * The calls come from one caller at a time. No session or engine call is made while [lock] is held.
 */
internal class AvPlayerNodeLiveEngine(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosLivePlatform,
    private val managesAudioSession: Boolean,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : LiveOutputEngine {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var source: LiveRenderSource? = null
    private var output: Output? = null
    private var focus: OtherAppsAudio? = null
    private var builtInOutput: BuiltInOutput = BuiltInOutput.LOUDSPEAKER

    /** Buffers pulled from the source and buffers played or dropped, since [open]. */
    private val pulled: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val played: MutableStateFlow<Long> = MutableStateFlow(0L)

    override fun setOtherApps(otherApps: OtherAppsAudio?): LiveResult<Unit> {
        if (!managesAudioSession && otherApps != null) {
            return LiveResult.Failure(
                LivePlaybackError.UnsupportedOtherApps(otherApps, Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)),
            )
        }
        lock.exclusive { this.focus = otherApps }
        return LiveResult.Success(Unit)
    }

    override fun setBuiltInOutput(output: BuiltInOutput): LiveResult<Unit> {
        lock.exclusive { builtInOutput = output }
        return LiveResult.Success(Unit)
    }

    /** Media is never heard at the ear, and an app-owned session cannot be steered there. */
    private fun outputRefusal(usage: LivePlaybackUsage): LivePlaybackError? {
        val output: BuiltInOutput = lock.exclusive { builtInOutput }
        if (output != BuiltInOutput.EARPIECE) return null
        val code: UnsupportedCode = when {
            !managesAudioSession || usage == LivePlaybackUsage.MEDIA -> UnsupportedCode.COMBINATION_NOT_OFFERED
            !platform.hasEarpiece() -> UnsupportedCode.HARDWARE_ABSENT
            else -> return null
        }
        return LivePlaybackError.UnsupportedOutput(output, Unsupported(code))
    }

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        close()
        outputRefusal(usage)?.let { return LiveResult.Failure(it) }
        val opened = Output(format, usage, volume)
        lock.exclusive { output = opened }
        opened.observeSession()
        return try {
            if (managesAudioSession) {
                opened.hold = session.acquire(
                    sessionNeed(
                        lock.exclusive { focus },
                        usage,
                        earpiece = lock.exclusive { builtInOutput } == BuiltInOutput.EARPIECE,
                    ),
                )
            }
            opened.lease = host.attach(opened)
            LiveResult.Success(Unit)
        } catch (refused: AudioSessionRefusedException) {
            close()
            LiveResult.Failure(LivePlaybackError.SessionRefused(refused.errorDomain, refused.errorCode))
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            close()
            LiveResult.Failure(LivePlaybackError.EngineFailure(broken))
        }
    }

    // A session that does not mix stops the audio of other apps by itself, which is the default and STOP; they come
    // back only if the session is deactivated: a paused or lowered one and a conversation ask for it, the default
    // accepts it, and STOP refuses it.
    private fun sessionNeed(
        focus: OtherAppsAudio?,
        usage: LivePlaybackUsage,
        earpiece: Boolean,
    ): AudioSessionNeed = AudioSessionNeed(
        input = false,
        mode = AudioSessionMode.DEFAULT,
        options = AudioSessionOptions(
            mixWithOthers = focus == OtherAppsAudio.MIX,
            duckOthers = focus == OtherAppsAudio.DUCK,
            // PlayAndRecord drops a headset's music link unless it is asked for.
            bluetoothA2dp = earpiece,
        ),
        owner = "audio-player-live",
        resumesOthers = when (focus) {
            OtherAppsAudio.PAUSE, OtherAppsAudio.DUCK -> true
            null -> usage == LivePlaybackUsage.VOICE_COMMUNICATION
            OtherAppsAudio.STOP, OtherAppsAudio.MIX -> false
        },
        leavesOthersStopped = focus == OtherAppsAudio.STOP,
        playAndRecord = earpiece,
        interruptsOthers = focus == null,
    )

    override fun setRenderSource(source: LiveRenderSource) {
        lock.exclusive { this.source = source }
    }

    override fun start(): LiveResult<Unit> {
        val current: Output = lock.exclusive { output }
            ?: return LiveResult.Failure(LivePlaybackError.EngineFailure(null))
        return try {
            val lease: AudioEngineLease = checkNotNull(current.lease)
            // After an interruption the session may be inactive and the engine stopped behind the lease's back.
            if (lock.exclusive { current.interrupted }) {
                current.hold?.reactivate()
                lease.stop()
            }
            lease.start()
            lock.exclusive {
                current.interrupted = false
                current.running = true
            }
            current.playAndFill()
            LiveResult.Success(Unit)
        } catch (refused: AudioSessionRefusedException) {
            LiveResult.Failure(LivePlaybackError.SessionRefused(refused.errorDomain, refused.errorCode))
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            LiveResult.Failure(LivePlaybackError.EngineFailure(broken))
        }
    }

    override fun pause(): LiveResult<Unit> {
        lock.exclusive {
            output?.running = false
            output?.node?.pause()
        }
        return LiveResult.Success(Unit)
    }

    override fun flush() {
        val current: Output = lock.exclusive {
            output?.also {
                // Completions of what is dropped now must not queue new audio.
                it.generation++
                it.queued = 0
            }
        } ?: return
        current.node?.stop()
        lock.exclusive { played.value = pulled.value }
        current.playAndFill()
    }

    override suspend fun drain() {
        val target: Long = pulled.value
        played.first { it >= target }
    }

    override fun close() {
        val current: Output = lock.exclusive {
            output?.also {
                it.running = false
                it.generation++
                output = null
            }
        } ?: return
        current.observer?.cancel()
        val _ = runCatching { current.lease?.release() }
        current.lease = null
        current.hold?.release()
        current.hold = null
        // Nothing is left to wait for.
        lock.exclusive { played.value = pulled.value }
    }

    private inner class Output(
        private val format: LiveAudioFormat,
        usage: LivePlaybackUsage,
        private val volume: Float,
    ) : AudioEngineClient {

        var hold: AudioSessionHold? = null
        var lease: AudioEngineLease? = null
        var observer: Job? = null

        // Guarded by `lock`.
        var node: LiveNode? = null
        var running: Boolean = false
        var interrupted: Boolean = false
        var generation: Int = 0
        var queued: Int = 0

        private val framesPerBuffer: Int = format.sampleRate / BUFFERS_PER_SECOND

        // A buffer is reported done only once it was heard, the output's delay after it was rendered: the
        // queue has to cover that delay too, or a Bluetooth output runs dry between two completions.
        var depth: Int = QUEUED_BUFFERS
            private set

        /** Takes the delay of the route as it is now. Never called with `lock` held. */
        fun measureDelay() {
            val delayed: Int = ceil(platform.outputDelaySeconds() * BUFFERS_PER_SECOND).toInt()
            lock.exclusive { depth = (QUEUED_BUFFERS + delayed).coerceAtMost(MAX_QUEUED_BUFFERS) }
        }

        override val kind: AudioEngineClientKind = AudioEngineClientKind.PLAYER

        // The host applies it only next to an input, so a player alone never opens the microphone.
        override val voiceProcessing: Boolean = usage == LivePlaybackUsage.VOICE_COMMUNICATION

        /**
         * Starts the node and queues audio, if the output is meant to be playing. A node may only play
         * on a running engine: while the system has stopped it, the configuration change or the next
         * [start] does this instead. Never called with `lock` held.
         */
        fun playAndFill() {
            measureDelay()
            lease?.ifRunning {
                lock.exclusive {
                    if (output !== this || !running) return@exclusive
                    // The system can stop the engine between the check above and here; it is then treated as
                    // stopped, and the configuration change or the next start plays.
                    try {
                        node?.play()
                    } catch (@Suppress("SwallowedException") refused: AudioEngineException) {
                        return@exclusive
                    }
                    fill()
                }
            }
        }

        // Called with `lock` held.
        fun fill() {
            val target: LiveNode = node ?: return
            val renderer: LiveRenderSource = source ?: return
            while (queued < depth) {
                val samples = FloatArray(framesPerBuffer * format.channelCount)
                renderer.render(samples, 0, framesPerBuffer)
                queued++
                pulled.update { it + 1 }
                val scheduled: Int = generation
                // Never blocks the platform's completion thread.
                try {
                    target.schedule(samples, framesPerBuffer) { lock.submit { onPlayed(scheduled) } }
                } catch (@Suppress("SwallowedException") refused: AudioEngineException) {
                    // Counted as played, as a dropped buffer is, or drain() would wait for it for ever.
                    queued--
                    played.update { it + 1 }
                    return
                }
            }
        }

        private fun onPlayed(scheduled: Int) {
            if (output !== this || scheduled != generation) return
            queued--
            played.update { it + 1 }
            if (running) fill()
        }

        fun observeSession() {
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { event: AudioSessionEvent -> onSessionEvent(event) }
            }
        }

        private fun onSessionEvent(event: AudioSessionEvent) {
            // Another route, another delay; the next completion queues up to it.
            if (event is AudioSessionEvent.RouteChanged) measureDelay()
            lock.exclusive {
                if (output !== this) return@exclusive
                val listener: LiveRenderSource = source ?: return@exclusive
                when (event) {
                    is AudioSessionEvent.InterruptionBegan -> {
                        interrupted = true
                        // Stays paused until start(): the system's end of the interruption resumes nothing.
                        running = false
                        node?.pause()
                        listener.onInterrupted()
                    }
                    is AudioSessionEvent.InterruptionEnded -> listener.onInterruptionEnded(event.shouldResume)
                    is AudioSessionEvent.RouteChanged -> listener.onRouteChanged(platform.outputRoute())
                    // Reported through the dead engine lease.
                    AudioSessionEvent.MediaServicesReset -> Unit
                }
            }
        }

        override fun onAttach(engine: AudioEngineInstance) {
            val created: LiveNode = platform.createNode(engine, format, volume)
            lock.exclusive { node = created }
        }

        override fun onDetach(engine: AudioEngineInstance) {
            drop()
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            drop()
            onAttach(engine)
            if (!lock.exclusive { running }) return
            // A node may only play on a running engine, and the host restarts it only after every client was told.
            lease?.start()
            playAndFill()
        }

        override fun onEngineFailed(error: Throwable) {
            drop()
            lock.exclusive {
                running = false
                if (output === this) source?.onFailed(LivePlaybackError.EngineFailure(error))
            }
        }

        // What the old node still held is gone with it.
        private fun drop() {
            val old: LiveNode? = lock.exclusive {
                generation++
                queued = 0
                played.value = pulled.value
                node.also { node = null }
            }
            old?.close()
        }
    }
}
