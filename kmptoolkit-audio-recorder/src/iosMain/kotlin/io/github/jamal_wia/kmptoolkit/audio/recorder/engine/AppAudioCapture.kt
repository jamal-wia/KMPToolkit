@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.convertChannels
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.playbackOrDefault
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AUDIO_ENGINE_BUSY_DOMAIN
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioFrames
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioSubscription
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClient
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClientKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineLease
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineResetException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

/**
 * Records what the suite itself plays: the live player and the monitor, read from the shared engine's mixer, and the
 * file and video players, whose `AVPlayer` audio is added to the mixer's as it arrives, without aligning clocks. A
 * streamed (HLS) item cannot be tapped and is not heard.
 *
 * With [managesAudioSession] `false` no session hold is taken and the app's own category applies.
 */
internal class AppAudioCapture(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosMixerTapPlatform,
    private val players: IosPlayerAudioPlatform,
    private val managesAudioSession: Boolean,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AudioInputEngine {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var current: Capture? = null

    /**
     * Held around every use of a capture's lease and hold, which the session observer shares with the caller. The
     * engine's callbacks never take it.
     */
    private val attachments: StateMachineLock = StateMachineLock()

    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow<List<AudioDeviceInfo>>(emptyList()).asStateFlow()

    // The app's own audio needs no permission.
    override fun permission(): PermissionState = PermissionState.GRANTED

    override suspend fun support(request: RecordingRequest): SupportReport {
        val none = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        return SupportReport(
            format = Support.Unknown,
            sources = if (request.sources.isThisApp()) Support.Supported else none,
            processing = ProcessingFeature.entries.associateWith { none },
            codecs = emptyMap(),
            input = Support.Unknown,
            monitoring = none,
            pauseKeepInput = Support.Supported,
            silenceReporting = none,
            captureTimestamps = Support.Supported,
            privacySensitive = none,
            // Without a microphone nothing routes to the earpiece, and the app's own session is left alone.
            playback = if (managesAudioSession && request.playback?.builtInOutput != BuiltInOutput.EARPIECE) {
                Support.Supported
            } else {
                Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            },
        )
    }

    private fun sessionNeed(others: OtherAppsAudio): AudioSessionNeed = AudioSessionNeed(
        input = false,
        mode = AudioSessionMode.DEFAULT,
        options = AudioSessionOptions(
            mixWithOthers = others == OtherAppsAudio.MIX,
            duckOthers = others == OtherAppsAudio.DUCK,
        ),
        owner = "audio-recorder-app",
        resumesOthers = others == OtherAppsAudio.PAUSE || others == OtherAppsAudio.DUCK,
        leavesOthersStopped = others == OtherAppsAudio.STOP,
    )

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val request: RecordingRequest = spec.request
        if (!request.sources.isThisApp()) {
            return refused(RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.PLATFORM_CANNOT)))
        }
        request.processing.firstAsked()?.let {
            return refused(RecorderError.UnsupportedProcessing(it, Unsupported(UnsupportedCode.PLATFORM_CANNOT)))
        }
        val capture = Capture(spec, sink)
        lock.exclusive { current = capture }
        capture.observeSession()
        var othersMixed = false
        return try {
            if (managesAudioSession) {
                capture.hold = try {
                    session.acquire(sessionNeed(request.playbackOrDefault.otherApps))
                } catch (refused: AudioSessionRefusedException) {
                    val policy: PlaybackPolicy = request.playbackOrDefault
                    // A best-effort wish gives way to mixing, which is refused less often.
                    if (policy.otherAppsRequired || policy.otherApps == OtherAppsAudio.MIX) throw refused
                    othersMixed = true
                    session.acquire(sessionNeed(OtherAppsAudio.MIX))
                }
            }
            capture.lease = host.attach(capture)
            val subscription: AppAudioSubscription = players.subscribe()
            lock.exclusive { capture.playerAudio = subscription }
            EngineOpenResult.Opened(
                format = ActualFormat(
                    requested = request.format,
                    deviceSampleRate = capture.tap?.deviceSampleRate,
                    deviceChannelCount = capture.tap?.deviceChannelCount,
                    capturePrecision = CapturePrecision.FLOAT32,
                    resampledFrom = null,
                ),
                input = ActualInput(null, InputKind.DEVICE_AUDIO, capture.tap?.deviceSampleRate),
                processing = iosAppliedProcessing(voiceProcessing = false, gainControl = false, microphoneMode = null),
                otherApps = OtherAppsAudio.MIX.takeIf { othersMixed },
            )
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            close()
            if (broken is AudioEngineException && broken.errorDomain == AUDIO_ENGINE_BUSY_DOMAIN) {
                // One tap per bus: another recording of this app's audio holds it, for now.
                refused(RecorderError.StartRefused(StartRefusal.BUSY))
            } else if (broken is AudioSessionRefusedException) {
                refused(
                    RecorderError.StartRefused(iosStartRefusal(broken.errorCode) ?: StartRefusal.SESSION_REFUSED),
                )
            } else {
                refused(RecorderError.EngineFailure(RecorderOperation.PREPARE, broken))
            }
        }
    }

    override fun start(): EngineCallResult = run(RecorderOperation.START)

    override fun resume(): EngineCallResult = run(RecorderOperation.RESUME)

    override fun pause(): EngineCallResult {
        // A pause the app asked for loses nothing.
        lock.exclusive {
            current?.let {
                it.delivering = false
                it.forgetGap()
            }
        }
        return EngineCallResult.Success
    }

    override fun stop() {
        val capture: Capture = lock.exclusive {
            current?.also {
                it.delivering = false
                it.stopped = true
            }
        } ?: return
        capture.observer?.cancel()
        lock.exclusive { capture.regaining?.cancel() }
        capture.playerAudio?.close()
        attachments.exclusive {
            val _ = runCatching { capture.lease?.release() }
            capture.lease = null
            capture.hold?.release()
            capture.hold = null
        }
    }

    override fun close() {
        stop()
        lock.exclusive { current = null }
    }

    private fun run(operation: RecorderOperation): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(operation))
        return attachments.exclusive { runAttached(capture, operation) }
    }

    // Called with `attachments` held.
    private fun runAttached(capture: Capture, operation: RecorderOperation): EngineCallResult =
        try {
            val lease: AudioEngineLease = checkNotNull(capture.lease)
            val interrupted: Boolean = lock.exclusive {
                capture.delivering = true
                capture.discardPlayers()
                if (operation == RecorderOperation.START) capture.forgetGap()
                if (operation == RecorderOperation.RESUME && capture.interrupted) capture.afterInterruption = true
                capture.interrupted || capture.sessionAway
            }
            if (interrupted) {
                // The system left the session inactive and stopped the engine behind the lease's back.
                capture.hold?.reactivate()
                lease.stop()
            }
            if (lock.exclusive { capture.untapped }) {
                // Only an attach reaches the engine queue, which the tap belongs to.
                lease.release()
                host.attach(capture).also { capture.lease = it }.start()
            } else {
                lease.start()
            }
            lock.exclusive {
                capture.interrupted = false
                capture.sessionAway = false
                capture.regaining?.cancel()
                capture.started = true
            }
            EngineCallResult.Success
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            lock.exclusive { capture.delivering = false }
            EngineCallResult.Failure(RecorderError.EngineFailure(operation, broken))
        }

    private fun refused(error: RecorderError): EngineOpenResult = EngineOpenResult.Refused(error)

    /** [lease] and [hold] belong to the caller's thread, [tap] to the engine queue. */
    private inner class Capture(private val spec: EngineOpenSpec, private val sink: EngineSink) : AudioEngineClient {

        var hold: AudioSessionHold? = null
        var lease: AudioEngineLease? = null
        var tap: InputTap? = null
            private set

        var observer: Job? = null
            private set

        /** What the players play; drained on the mixer tap's thread. Written under `lock`. */
        var playerAudio: AppAudioSubscription? = null

        // Guarded by `lock`.
        var delivering: Boolean = false
        var stopped: Boolean = false
        var interrupted: Boolean = false
        var started: Boolean = false

        // A route disconnection deactivated the session and it is not back yet, and the second attempt to take it.
        var sessionAway: Boolean = false
        var regaining: Job? = null
        private var absorbedDisconnect: Boolean = false
        private var restarted: Boolean = false

        /** A configuration change left the mixer without a tap. */
        var untapped: Boolean = false
        var afterInterruption: Boolean = false
        private var lastEndNanos: Long? = null
        private var first: Boolean = true

        // Guarded by `lock`.
        private val players: MutableMap<Any, PlayerTrack> = mutableMapOf()

        // Called with `lock` held.
        private fun mixPlayers(samples: FloatArray, frames: Int) {
            val format = spec.request.format
            playerAudio?.drain { source: Any, audio: AppAudioFrames ->
                if (audio.channelCount !in 1..2 || audio.sampleRate <= 0) return@drain
                val track: PlayerTrack = players.getOrPut(source) { PlayerTrack() }
                // At most a second is held back; what a stalled mixer tap cannot take is dropped and not counted
                // as lost: the mixer's stream is the recording's timeline, and it has no hole.
                track.add(audio, format.sampleRate, format.channelCount)
            }
            val entries = players.values.iterator()
            while (entries.hasNext()) {
                val track: PlayerTrack = entries.next()
                track.mixInto(samples, frames)
                // A player that has ended sends nothing more: after a second its state goes.
                if (track.idleFrames >= format.sampleRate) entries.remove()
            }
        }

        // Called with `lock` held.
        fun discardPlayers() {
            playerAudio?.drain { _, _ -> }
            players.clear()
        }

        // Called with `lock` held.
        fun forgetGap() {
            discardPlayers()
            lastEndNanos = null
            afterInterruption = false
            restarted = false
        }

        fun observeSession() {
            // Undispatched: the flow has no replay, so it must be collected before the session is acquired.
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { onSessionEvent(it) }
            }
        }

        private fun onSessionEvent(event: AudioSessionEvent) {
            // Losing the output is no interruption of this recording, unless the session is the app's: only the app
            // can activate that one again.
            if (event is AudioSessionEvent.InterruptionBegan && event.routeDisconnected && managesAudioSession) {
                regainRoute()
                return
            }
            // Decided under the lock, reported outside it: the sink may run work that waits for another thread.
            val reported: EngineEvent? = lock.exclusive {
                if (current !== this || stopped) return@exclusive null
                when (event) {
                    is AudioSessionEvent.InterruptionBegan -> {
                        interrupted = true
                        first = true
                        absorbedDisconnect = false
                        sessionAway = false
                        regaining?.cancel()
                        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(event.wasSuspended))
                    }
                    is AudioSessionEvent.InterruptionEnded -> {
                        // The end of a disconnection that was never reported as an interruption.
                        val swallowed: Boolean = absorbedDisconnect && !interrupted
                        absorbedDisconnect = false
                        if (swallowed) null else EngineEvent.InterruptionEnded(event.shouldResume)
                    }
                    // The dead engine lease reports a reset; this app's audio has no input route.
                    is AudioSessionEvent.RouteChanged, AudioSessionEvent.MediaServicesReset -> null
                }
            }
            if (reported != null) sink.onEvent(spec.generation, 0, reported)
        }

        /** Takes the session back and restarts the tap; a refusal is tried once more, then it is an interruption. */
        private fun regainRoute() {
            attachments.exclusive {
                val concerned: Boolean = lock.exclusive {
                    if (current !== this || stopped || interrupted) return@exclusive false
                    absorbedDisconnect = true
                    sessionAway = true
                    true
                }
                if (!concerned || takeBack()) return@exclusive
                lock.exclusive {
                    regaining?.cancel()
                    regaining = CoroutineScope(eventDispatcher).launch {
                        delay(RESTART_RETRY)
                        regainAgain()
                    }
                }
            }
        }

        private fun regainAgain() {
            var interruption: EngineEvent? = null
            var gaveUp = false
            attachments.exclusive {
                val wanted: Boolean = lock.exclusive { sessionAway && current === this && !stopped && !interrupted }
                if (!wanted || takeBack()) return@exclusive
                interruption = lock.exclusive {
                    sessionAway = false
                    interrupted = true
                    first = true
                    absorbedDisconnect = false
                    // Nothing will say this interruption is over: a recording that captures is told so here.
                    gaveUp = delivering
                    EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false))
                }
            }
            interruption?.let { sink.onEvent(spec.generation, 0, it) }
            if (gaveUp) sink.onEvent(spec.generation, 0, EngineEvent.InterruptionEnded(shouldResume = false))
        }

        // Called with `attachments` held. False when the system refuses the session.
        private fun takeBack(): Boolean {
            try {
                hold?.reactivate()
            } catch (@Suppress("SwallowedException") refused: AudioSessionRefusedException) {
                return false
            }
            val running: AudioEngineLease? = lock.exclusive {
                sessionAway = false
                lease.takeIf { started }
            }
            if (running != null) restart(running, lastTry = false)
            return true
        }

        // Called with `attachments` held. A refused start is tried once more, then the recording has no input left.
        private fun restart(running: AudioEngineLease, lastTry: Boolean) {
            try {
                running.stop()
                lock.exclusive { restarted = true }
                running.start()
            } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") broken: Throwable) {
                if (lastTry) {
                    lock.exclusive { delivering = false }
                    sink.onEvent(spec.generation, 0, EngineEvent.Died(null))
                } else {
                    lock.exclusive {
                        regaining?.cancel()
                        regaining = CoroutineScope(eventDispatcher).launch {
                            delay(RESTART_RETRY)
                            restartAgain()
                        }
                    }
                }
            }
        }

        private fun restartAgain() {
            attachments.exclusive {
                val running: AudioEngineLease = lock.exclusive {
                    lease.takeIf { current === this && !stopped && !interrupted && !sessionAway && started }
                } ?: return@exclusive
                restart(running, lastTry = true)
            }
        }

        override val kind: AudioEngineClientKind = AudioEngineClientKind.MIXER_TAP

        override fun onAttach(engine: AudioEngineInstance) {
            val format = spec.request.format
            tap = platform.installMixerTap(engine, format.sampleRate, ::deliver)
            lock.exclusive { untapped = false }
        }

        override fun onDetach(engine: AudioEngineInstance) {
            tap?.remove()
            tap = null
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            onDetach(engine)
            lock.exclusive { untapped = true }
            onAttach(engine)
        }

        override fun onEngineFailed(error: Throwable) {
            val died: Boolean = lock.exclusive {
                if (current !== this || stopped) return@exclusive false
                // An interrupted session refuses every start; resuming restarts the engine.
                if ((interrupted || sessionAway) && error !is AudioEngineResetException) return@exclusive false
                delivering = false
                true
            }
            if (died) sink.onEvent(spec.generation, 0, EngineEvent.Died(null))
        }

        private fun deliver(block: CaptureBlock) {
            if (block.frames <= 0) return
            val announce: Boolean = lock.exclusive {
                val due: Boolean = current === this && delivering && first
                if (due) first = false
                due
            }
            // Outside the lock, and before the audio it is about.
            if (announce) sink.onEvent(spec.generation, 0, EngineEvent.FirstAudio)
            var restart: Long? = null
            lock.exclusive {
                if (current !== this || !delivering || !restarted) return@exclusive
                val time: Long? = block.hostTimeNanos
                val previousEnd: Long? = lastEndNanos
                if (time != null && previousEnd != null) {
                    val gap: Long = (time - previousEnd) * spec.request.format.sampleRate / NANOS_PER_SECOND
                    if (gap >= block.frames) restart = gap
                }
                restarted = false
            }
            // Before the audio it is about, and outside the lock.
            restart?.let { sink.onEvent(spec.generation, 0, EngineEvent.Restarted(it)) }
            lock.exclusive {
                if (current !== this) return@exclusive
                if (!delivering) {
                    discardPlayers()
                    return@exclusive
                }
                val rate: Int = spec.request.format.sampleRate
                val time: Long? = block.hostTimeNanos
                val previousEnd: Long? = lastEndNanos
                var platformGap: Long = block.lostFrames
                if (afterInterruption) {
                    if (time != null && previousEnd != null) {
                        val gap: Long = (time - previousEnd) * rate / NANOS_PER_SECOND
                        if (gap >= block.frames) platformGap = maxOf(gap, platformGap)
                    }
                    afterInterruption = false
                }
                lastEndNanos = time?.plus(block.frames * NANOS_PER_SECOND / rate)
                // The reported restart covers what the tap counts as lost.
                if (restart != null) platformGap = 0
                // The mixer's channels become the recording's before the players are added to them.
                val channels: Int = spec.request.format.channelCount
                val samples: FloatArray = if (block.channelCount == channels) {
                    block.samples
                } else {
                    convertChannels(block.samples, 0, block.frames, block.channelCount, channels)
                }
                mixPlayers(samples, block.frames)
                sink.onAudio(
                    generation = spec.generation,
                    track = 0,
                    buffer = samples,
                    offset = 0,
                    frames = block.frames,
                    channelCount = spec.request.format.channelCount,
                    precision = CapturePrecision.FLOAT32,
                    captureTimeNanos = block.hostTimeNanos,
                    platformGapFrames = platformGap,
                )
            }
        }
    }
}

/** One player's converted audio that is not mixed in yet, kept in the chunks it came in. */
private class PlayerTrack {
    private var converter: InterleavedConverter? = null
    private val chunks: ArrayDeque<FloatArray> = ArrayDeque()

    /** Samples of the first chunk already mixed. */
    private var head: Int = 0
    private var held: Int = 0

    /** Output frames mixed since this player last had anything to add. */
    var idleFrames: Int = 0
        private set

    fun add(audio: AppAudioFrames, sampleRate: Int, channelCount: Int) {
        val known: InterleavedConverter? = converter
        val used: InterleavedConverter = if (
            known != null && known.sourceSampleRate == audio.sampleRate &&
            known.sourceChannelCount == audio.channelCount
        ) {
            known
        } else {
            InterleavedConverter(audio.sampleRate, audio.channelCount, sampleRate, channelCount).also { converter = it }
        }
        val chunk: FloatArray = used.convert(audio.samples)
        idleFrames = 0
        if (chunk.isEmpty()) return
        chunks.addLast(chunk)
        held += chunk.size
        var excess: Int = held - sampleRate * channelCount
        while (excess > 0) {
            val drop: Int = minOf(excess, chunks.first().size - head)
            consume(drop)
            excess -= drop
        }
    }

    fun mixInto(samples: FloatArray, frames: Int) {
        if (held == 0) {
            idleFrames += frames
            return
        }
        var at = 0
        while (at < samples.size && held > 0) {
            val chunk: FloatArray = chunks.first()
            val count: Int = minOf(samples.size - at, chunk.size - head)
            for (index in 0 until count) {
                samples[at + index] = (samples[at + index] + chunk[head + index]).coerceIn(-1f, 1f)
            }
            at += count
            consume(count)
        }
    }

    /** Takes [count] samples, at most what is left of the first chunk. */
    private fun consume(count: Int) {
        head += count
        held -= count
        if (head == chunks.first().size) {
            chunks.removeFirst()
            head = 0
        }
    }
}

private fun AudioSources.isThisApp(): Boolean =
    microphoneInput == null && deviceAudioScope == DeviceAudioScope.ThisApp

private fun ProcessingRequest.firstAsked(): ProcessingFeature? = when {
    noiseSuppression == Toggle.ON -> ProcessingFeature.NOISE_SUPPRESSION
    echoCancellation == Toggle.ON -> ProcessingFeature.ECHO_CANCELLATION
    gainControl == Toggle.ON -> ProcessingFeature.GAIN_CONTROL
    voiceIsolation == Toggle.ON -> ProcessingFeature.VOICE_ISOLATION
    else -> null
}
