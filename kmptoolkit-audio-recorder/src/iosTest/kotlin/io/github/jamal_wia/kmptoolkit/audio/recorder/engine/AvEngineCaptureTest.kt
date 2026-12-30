@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEnginePort
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCategory
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionControl
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.core.audio.SessionSnapshot
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.Foundation.NSNotificationCenter
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlin.time.Duration.Companion.seconds
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonBuiltInMicMuted
import kotlin.test.Test
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class Control : AudioSessionControl {
    val log: MutableList<String> = mutableListOf()
    var lastOptions: AudioSessionOptions? = null
    var refuseActivation: Long? = null
    override fun snapshot(): SessionSnapshot = SessionSnapshot(null, null, 0u)
    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        log += "configure $category $mode hfp=${options.bluetoothHfp}"
        lastOptions = options
    }
    var refuseNonMixing: Boolean = false

    override fun activate() {
        if (refuseNonMixing && lastOptions?.mixWithOthers != true) {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.ACTIVATE, "NSOSStatus", 1L, "no")
        }
        refuseActivation?.let {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.ACTIVATE, "NSOSStatus", it, "no")
        }
        log += "activate"
    }
    override fun deactivate() { log += "deactivate" }
    override fun deactivateQuietly() { log += "deactivateQuietly" }
    var quietAlerts: Boolean = false
    override fun prefersNoSystemAlertInterruptions(): Boolean = quietAlerts
    override fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
        quietAlerts = prefers
        log += "alerts $prefers"
    }
    override fun restore(snapshot: SessionSnapshot) { log += "restore" }
    /** Runs inside [setPreferredInput], to land a call in the middle of a move. */
    var onPrefer: () -> Unit = {}

    override fun setPreferredInput(port: String?) {
        log += "prefer $port"
        onPrefer()
    }
}

internal class Instance : AudioEngineInstance {
    override val engine: AVAudioEngine? = null
    override var isRunning: Boolean = false
    var voice: Boolean = false
    var refuseStarts: Int = 0
    override fun setVoiceProcessing(enabled: Boolean) { voice = enabled }
    override fun start() {
        if (refuseStarts > 0) {
            refuseStarts--
            throw AudioEngineException("refused")
        }
        isRunning = true
    }
    override fun stop() { isRunning = false }
    override fun close() = Unit
}

internal class Port : AudioEnginePort {
    val instances: MutableList<Instance> = mutableListOf()
    var changed: () -> Unit = {}
    var reset: () -> Unit = {}
    override fun <T> onQueue(block: () -> T): T = block()
    override fun open(onConfigurationChange: () -> Unit): AudioEngineInstance {
        changed = onConfigurationChange
        return Instance().also { instances += it }
    }
    override fun observeMediaServicesReset(onReset: () -> Unit) { reset = onReset }
}

internal fun device(id: String, kind: InputKind): AudioDeviceInfo =
    AudioDeviceInfo(AudioDeviceId(id), kind, id, true, false, emptyList(), 1)

internal class CaptureFake : IosCapturePlatform {
    var granted: PermissionState = PermissionState.GRANTED
    var ports: List<AudioDeviceInfo> = listOf(device("mic", InputKind.BUILT_IN))
    var current: AudioDeviceInfo? = ports.first()
    var categoryOk: Boolean = true
    var mode: SystemMicrophoneMode? = SystemMicrophoneMode.STANDARD
    var channels: Int = 1
    var broken: Boolean = false
    var taps: Int = 0
    var removed: Int = 0
    var block: (CaptureBlock) -> Unit = {}
    var gain: Boolean? = null
    val channelRequests: MutableList<String> = mutableListOf()

    override fun preferInputChannels(count: Int) {
        channelRequests += "prefer $count"
    }

    override fun resetInputChannels() {
        channelRequests += "reset"
    }
    var output: AudioOutputKind? = AudioOutputKind.LOUDSPEAKER

    override fun currentOutput(): AudioOutputKind? = output
    override fun permission(): PermissionState = granted
    override fun inputs(): List<AudioDeviceInfo> = ports
    override fun currentInput(): AudioDeviceInfo? = current
    override fun categoryAllowsRecording(): Boolean = categoryOk
    override fun microphoneMode(): SystemMicrophoneMode? = mode
    override fun showMicrophoneModePicker(): Support = Support.Supported
    override fun gainControlActive(engine: AudioEngineInstance): Boolean = gain == true
    override fun installTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap {
        if (broken) throw AudioEngineException("no input")
        taps++
        block = onBlock
        return object : InputTap {
            override val deviceSampleRate: Int = 44_100
            override val deviceChannelCount: Int = channels
            override fun remove() { removed++ }
        }
    }
    override fun voiceProcessingActive(engine: AudioEngineInstance): Boolean = (engine as Instance).voice
    override fun setGainControl(engine: AudioEngineInstance, enabled: Boolean) { gain = enabled }
}

internal class SinkFake : EngineSink {
    var onReported: (EngineEvent) -> Unit = {}

    val events: MutableList<EngineEvent> = mutableListOf()
    val audio: MutableList<String> = mutableListOf()
    val gaps: MutableList<Long> = mutableListOf()
    val channelCounts: MutableList<Int> = mutableListOf()
    override fun onAudio(
        generation: Long,
        track: Int,
        buffer: FloatArray,
        offset: Int,
        frames: Int,
        channelCount: Int,
        precision: CapturePrecision,
        captureTimeNanos: Long?,
        platformGapFrames: Long,
    ) {
        audio += "$generation:$frames:$captureTimeNanos"
        gaps += platformGapFrames
        channelCounts += channelCount
    }
    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        events += event
        onReported(event)
    }
}

private const val SECOND: Long = 1_000_000_000L

class AvEngineCaptureTest {

    private val control = Control()
    private val port = Port()
    private val platform = CaptureFake()
    private val sink = SinkFake()
    private val center = NSNotificationCenter()

    private fun engine(manages: Boolean = true): AvEngineCapture = AvEngineCapture(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        managesAudioSession = manages,
        eventDispatcher = UnconfinedTestDispatcher(),
    )

    private fun request(
        processing: ProcessingRequest = ProcessingRequest.Off,
        sources: AudioSources = AudioSources.microphone(),
        pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
        playback: PlaybackPolicy = PlaybackPolicy(),
        inputSignal: InputSignal = InputSignal.AUTO,
        quietAlerts: Boolean = false,
    ): RecordingRequest = RecordingRequest(
        preferNoSystemAlertInterruptions = quietAlerts,
        inputSignal = inputSignal,
        playback = playback,
        outputs = RecordingOutputs(files = listOf(WavOutput(path = "/tmp/a.wav"))),
        sources = sources,
        processing = processing,
        pause = pause,
    )

    private fun block(time: Long?, frames: Int = 480) = CaptureBlock(FloatArray(frames), frames, time)

    private suspend fun AvEngineCapture.opened(request: RecordingRequest = request()): EngineOpenResult.Opened =
        assertIs<EngineOpenResult.Opened>(open(EngineOpenSpec(request, 7), sink))

    private suspend fun AvEngineCapture.refusal(request: RecordingRequest = request()): RecorderError =
        assertIs<EngineOpenResult.Refused>(open(EngineOpenSpec(request, 7), sink)).error

    private fun interruption(type: ULong, options: ULong = 0u) {
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to type, AVAudioSessionInterruptionOptionKey to options),
        )
    }

    @Test
    fun aRecordingThatPausedOrDuckedOthersGivesThemBackOverAPlayerToldToLeaveThemStopped() = runTest {
        for ((others, resumed) in listOf(
            OtherAppsAudio.PAUSE to true,
            OtherAppsAudio.DUCK to true,
            OtherAppsAudio.STOP to false,
            OtherAppsAudio.MIX to false,
        )) {
            val control = Control()
            val session = newAudioSessionCoordinator(control, NSNotificationCenter())
            val capture = AvEngineCapture(
                session = session,
                host = newAudioEngineHost(Port()),
                platform = CaptureFake(),
                managesAudioSession = true,
                eventDispatcher = UnconfinedTestDispatcher(),
            )
            val player: AudioSessionHold = session.acquire(
                AudioSessionNeed(
                    input = false,
                    mode = AudioSessionMode.DEFAULT,
                    owner = "player",
                    leavesOthersStopped = true,
                ),
            )
            capture.open(EngineOpenSpec(request(playback = PlaybackPolicy(otherApps = others)), 1), SinkFake())
            capture.close()
            player.release()

            assertEquals(resumed, "deactivate" in control.log, "$others")
        }
    }

    @Test
    fun noSystemAlertInterruptions_holdsOnlyWhileRecording_withEitherPause() = runTest {
        for (pause in PauseBehavior.entries) {
            val engine: AvEngineCapture = engine()
            control.log.clear()

            engine.open(EngineOpenSpec(request(pause = pause, quietAlerts = true), 1), sink)
            assertEquals(false, control.quietAlerts, "prepared, not recording: $pause")
            engine.start()
            assertEquals(true, control.quietAlerts, "recording: $pause")
            engine.pause()
            assertEquals(false, control.quietAlerts, "paused: $pause")
            engine.resume()
            assertEquals(true, control.quietAlerts, "resumed: $pause")
            engine.stop()
            assertEquals(false, control.quietAlerts, "stopped: $pause")
            engine.close()
            assertEquals(false, control.quietAlerts, "closed: $pause")
        }
    }

    @Test
    fun noSystemAlertInterruptions_closeWhileRecordingPutsTheAppsValueBack() = runTest {
        control.quietAlerts = true
        val engine: AvEngineCapture = engine()
        engine.open(EngineOpenSpec(request(quietAlerts = true), 1), sink)
        engine.start()

        engine.close()

        assertEquals(true, control.quietAlerts)
    }

    @Test
    fun noSystemAlertInterruptions_notAsked_leavesThePreferenceAlone() = runTest {
        val engine: AvEngineCapture = engine()
        engine.open(EngineOpenSpec(request(), 1), sink)
        engine.start()
        engine.close()

        assertTrue(control.log.none { it.startsWith("alerts") }, "${control.log}")
    }

    @Test
    fun noSystemAlertInterruptions_isRefusedWhereTheAppOwnsTheSession() = runTest {
        val result = engine(manages = false).open(EngineOpenSpec(request(quietAlerts = true), 1), sink)

        val error = assertIs<RecorderError.UnsupportedCaptureOption>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(CaptureOption.NO_SYSTEM_ALERT_INTERRUPTIONS, error.option)
        assertTrue(control.log.isEmpty(), "${control.log}")
    }

    @Test
    fun open_holdsAMeasurementInputSessionAndTapsWithoutDelivering() = runTest {
        val opened = engine().opened()

        assertEquals("configure PLAY_AND_RECORD MEASUREMENT hfp=false", control.log.first())
        assertEquals(44_100, opened.format.deviceSampleRate)
        assertNull(opened.format.resampledFrom)
        assertEquals(AudioDeviceId("mic"), opened.input?.device?.id)
        assertEquals(Applied.OFF, opened.processing.echoCancellation)
        platform.block(block(0))
        assertEquals(emptyList(), sink.audio)
    }

    /**
     * What the recorder does with an event may wait for the engine queue, and the queue waits for the
     * capture's lock in a configuration change: the event must not be reported under that lock.
     */
    @Test
    fun events_areReportedWithoutTheLockAConfigurationChangeTakes() = runTest {
        val engine = engine()
        engine.opened()
        assertEquals(EngineCallResult.Success, engine.start())
        var changed = false
        sink.onReported = { event ->
            if (event is EngineEvent.Interrupted) {
                val queue: Deferred<Unit> = GlobalScope.async(Dispatchers.Default) { port.changed() }
                // A hang guard only: with the lock held by this thread the change could never finish.
                runBlocking { withTimeout(60.seconds) { queue.await() } }
                changed = true
            }
        }

        interruption(AVAudioSessionInterruptionTypeBegan)

        assertTrue(changed)
    }

    @Test
    fun aRecording_playsThroughTheSpeakerAndBluetoothOutputByDefault() = runTest {
        engine().opened()

        assertEquals(AudioSessionOptions(bluetoothA2dp = true, defaultToSpeaker = true), control.lastOptions)
    }

    @Test
    fun thePlaybackPolicy_choosesTheEarpieceAndWhatOtherAppsDo() = runTest {
        engine().opened(request(playback = PlaybackPolicy(BuiltInOutput.EARPIECE, OtherAppsAudio.DUCK)))

        assertEquals(AudioSessionOptions(bluetoothA2dp = true, duckOthers = true), control.lastOptions)
    }

    @Test
    fun aBestEffortPause_givesWayToMixingWhereTheSessionRefusesToStopOthers() = runTest {
        control.refuseNonMixing = true
        val policy = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE, otherAppsRequired = false)

        val opened: EngineOpenResult.Opened = engine().opened(request(playback = policy))

        assertEquals(OtherAppsAudio.MIX, opened.otherApps)
        assertEquals(true, control.lastOptions?.mixWithOthers)
    }

    @Test
    fun theOutput_isToldAtOpenAndWhenItMoves() = runTest {
        val engine: AvEngineCapture = engine()
        assertEquals(AudioOutputKind.LOUDSPEAKER, engine.opened().output)

        platform.output = AudioOutputKind.BLUETOOTH
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

        assertEquals(
            listOf(EngineEvent.OutputChanged(AudioOutputKind.BLUETOOTH)),
            sink.events.filterIsInstance<EngineEvent.OutputChanged>(),
        )
    }

    @Test
    fun thePlaybackPolicy_isSupportedOnlyWhereTheLibraryHoldsTheSession() = runTest {
        assertEquals(Support.Supported, engine().support(request()).playback)
        assertEquals(
            Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)),
            engine(manages = false).support(request()).playback,
        )
    }

    @Test
    fun everyMicrophoneRecording_asksForItsChannelsAndTakesTheWishBack() = runTest {
        val engine: AvEngineCapture = engine()
        engine.opened()
        platform.current = device("usb", InputKind.USB)
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        engine.close()

        assertEquals(listOf("prefer 1", "prefer 1", "reset"), platform.channelRequests)
    }

    @Test
    fun aSessionTheAppManages_isAskedForNoChannels() = runTest {
        val engine: AvEngineCapture = engine(manages = false)
        engine.opened()
        engine.close()

        assertEquals(emptyList(), platform.channelRequests)
    }

    @Test
    fun aRefusedActivation_tellsWhy() = runTest {
        control.refuseActivation = 561145187L
        assertEquals(RecorderError.StartRefused(StartRefusal.BACKGROUND_RESTRICTED), engine().refusal())
        control.refuseActivation = 561017449L
        assertEquals(RecorderError.StartRefused(StartRefusal.BUSY), engine().refusal())
        control.refuseActivation = 1936290409L
        assertEquals(RecorderError.StartRefused(StartRefusal.BUSY), engine().refusal())
        control.refuseActivation = 1L
        assertEquals(RecorderError.StartRefused(StartRefusal.SESSION_REFUSED), engine().refusal())
    }

    @Test
    fun voiceProcessingSwitchedOff_setsTheRawSessionAgain() = runTest {
        engine().opened()
        // A voice-processing player attaches: the system turns the session into voice chat.
        port.instances.single().voice = true
        port.changed()
        control.log.clear()

        port.instances.single().voice = false
        port.changed()

        assertEquals("configure PLAY_AND_RECORD MEASUREMENT hfp=false", control.log.first())
    }

    @Test
    fun voiceProcessing_keepsOffTheMicrophoneOfABluetoothHeadset() = runTest {
        engine().opened(request(ProcessingRequest(noiseSuppression = Toggle.ON, echoCancellation = Toggle.ON)))

        assertEquals("prefer mic", control.log.single { it.startsWith("prefer") })
    }

    @Test
    fun aMutedBuiltInMicrophone_isItsOwnInterruption() = runTest {
        engine().opened()

        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(
                AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan,
                AVAudioSessionInterruptionReasonKey to AVAudioSessionInterruptionReasonBuiltInMicMuted,
            ),
        )

        assertEquals<List<EngineEvent>>(
            listOf(EngineEvent.Interrupted(InterruptionReason.BuiltInMicrophoneMuted)),
            sink.events,
        )
    }

    @Test
    fun refusals_leaveNoSessionHoldBehind() = runTest {
        platform.granted = PermissionState.DENIED
        assertEquals(RecorderError.PermissionDenied, engine().refusal())
        platform.granted = PermissionState.GRANTED
        platform.broken = true
        assertIs<RecorderError.EngineFailure>(engine().refusal())
        assertEquals("restore", control.log.last { it == "restore" || it == "activate" })
        platform.broken = false
        val echoOnly = engine().refusal(request(ProcessingRequest(echoCancellation = Toggle.ON)))
        assertEquals(
            ProcessingFeature.ECHO_CANCELLATION,
            assertIs<RecorderError.UnsupportedProcessing>(echoOnly).feature,
        )
        val missing = engine().refusal(request(sources = AudioSources.microphone(InputSelection.BluetoothHeadset())))
        assertEquals(
            UnsupportedCode.HARDWARE_ABSENT,
            assertIs<RecorderError.InputUnavailable>(missing).reason?.code,
        )
    }

    @Test
    fun secondCapture_isRefusedAsMicrophoneBusy() = runTest {
        val session = newAudioSessionCoordinator(control, center)
        val host = newAudioEngineHost(port)
        val first = AvEngineCapture(session, host, platform, true, UnconfinedTestDispatcher())
        val second = AvEngineCapture(session, host, platform, true, UnconfinedTestDispatcher())
        first.opened()

        assertEquals(RecorderError.MicrophoneBusy(null), second.refusal())
    }

    @Test
    fun unmanagedSession_isNotTouched_andNeedsARecordingCategory() = runTest {
        engine(manages = false).opened()
        assertEquals(emptyList(), control.log)
        platform.categoryOk = false
        assertIs<RecorderError.EngineFailure>(engine(manages = false).refusal())
    }

    @Test
    fun voiceProcessing_isAskedOfTheEngineAndReadBack() = runTest {
        val opened = engine().opened(request(ProcessingRequest.VoiceCommunicationStrict))

        assertEquals("configure PLAY_AND_RECORD VOICE_CHAT hfp=false", control.log.first())
        assertEquals(true, platform.gain)
        assertEquals(Applied.ON, opened.processing.echoCancellation)
        assertEquals(Applied.ON, opened.processing.gainControl)
    }

    @Test
    fun theSignalInForceIsToldFromTheSessionMode() = runTest {
        assertEquals(ActualSignal.RAW, engine().opened().input?.signal)
        assertEquals(
            ActualSignal.COMMUNICATION,
            engine().opened(request(ProcessingRequest.VoiceCommunicationStrict)).input?.signal,
        )
        // The mode is the app's own: nothing is claimed about it.
        assertEquals(ActualSignal.UNKNOWN, engine(manages = false).opened().input?.signal)
    }

    @Test
    fun anExplicitRawSignalIsTheMeasurementModeAndSpeechIsRefused() = runTest {
        val raw = engine().opened(request(inputSignal = InputSignal.RAW))
        assertEquals(ActualSignal.RAW, raw.input?.signal)
        assertEquals("configure PLAY_AND_RECORD MEASUREMENT hfp=false", control.log.first())

        control.log.clear()
        val speech = engine().refusal(request(inputSignal = InputSignal.SPEECH))
        assertEquals(
            RecorderError.UnsupportedCaptureOption(
                CaptureOption.INPUT_SIGNAL,
                Unsupported(UnsupportedCode.PLATFORM_CANNOT),
            ),
            speech,
        )
        assertEquals(emptyList(), control.log)
    }

    @Test
    fun anExplicitDefaultSignalIsTheDefaultModeWhereTheLibraryHoldsTheSession() = runTest {
        val opened = engine().opened(request(inputSignal = InputSignal.STANDARD))
        assertEquals(ActualSignal.STANDARD, opened.input?.signal)
        assertEquals("configure PLAY_AND_RECORD DEFAULT hfp=false", control.log.first())

        control.log.clear()
        assertEquals(
            RecorderError.UnsupportedCaptureOption(
                CaptureOption.INPUT_SIGNAL,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            ),
            engine(manages = false).refusal(request(inputSignal = InputSignal.STANDARD)),
        )
        assertEquals(emptyList(), control.log)
        assertEquals(Support.Supported, engine().support(request()).inputSignals[InputSignal.STANDARD])
    }

    @Test
    fun anExplicitRawSignalIsRefusedWithAFeatureAndWithASessionThatIsTheApps() = runTest {
        val withFeature = engine().refusal(
            request(ProcessingRequest.VoiceCommunicationStrict, inputSignal = InputSignal.RAW),
        )
        assertEquals(
            UnsupportedCode.COMBINATION_NOT_OFFERED,
            assertIs<RecorderError.UnsupportedProcessing>(withFeature).reason.code,
        )
        assertEquals(emptyList(), control.log)

        val unmanaged = engine(manages = false).refusal(request(inputSignal = InputSignal.RAW))
        assertEquals(
            RecorderError.UnsupportedCaptureOption(
                CaptureOption.INPUT_SIGNAL,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            ),
            unmanaged,
        )
    }

    @Test
    fun theSupportReportOffersRawWhereTheLibraryHoldsTheSession() = runTest {
        val managed = engine().support(request()).inputSignals
        val unmanaged = engine(manages = false).support(request()).inputSignals

        assertEquals(Support.Supported, managed[InputSignal.RAW])
        assertEquals(Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)), managed[InputSignal.SPEECH])
        assertEquals(Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)), unmanaged[InputSignal.RAW])
    }

    @Test
    fun selection_prefersThePortAfterTheSessionIsActive() = runTest {
        platform.ports = platform.ports + device("bt", InputKind.BLUETOOTH_SCO)
        engine().opened(request(sources = AudioSources.microphone(InputSelection.BluetoothHeadset(false))))

        assertEquals(
            listOf("configure PLAY_AND_RECORD MEASUREMENT hfp=true", "activate", "prefer bt"),
            control.log.take(3),
        )
    }

    @Test
    fun audio_flowsFromStartUntilStop_withFirstAudioOnce() = runTest {
        val capture = engine()
        capture.opened()
        assertEquals(EngineCallResult.Success, capture.start())
        platform.block(block(SECOND))
        platform.block(block(SECOND + 10_000_000))
        capture.stop()
        platform.block(block(SECOND + 20_000_000))

        assertEquals(listOf("7:480:$SECOND", "7:480:${SECOND + 10_000_000}"), sink.audio)
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), sink.events)
        assertEquals("deactivate", control.log.first { it == "deactivate" })
    }

    @Test
    fun configurationChange_retapsAndReportsTheGapByHostTime() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        platform.block(block(SECOND))
        port.changed()
        platform.block(block(2 * SECOND))

        assertEquals(2, platform.taps)
        // 480 frames are 10 ms at 48 kHz, so 990 ms are missing.
        assertEquals(
            listOf(EngineEvent.FirstAudio, EngineEvent.FirstAudio, EngineEvent.Restarted(47_520)),
            sink.events,
        )
        assertEquals(listOf(0L, 0L), sink.gaps)
    }

    @Test
    fun appPause_releasingTheInput_countsNoGap() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        platform.block(block(SECOND))
        assertEquals(EngineCallResult.Success, capture.pause())
        assertEquals(1, platform.removed)
        assertEquals(EngineCallResult.Success, capture.resume())
        platform.block(block(9 * SECOND))

        assertEquals(2, platform.taps)
        assertTrue(sink.events.none { it is EngineEvent.Restarted })
        assertEquals(2, sink.audio.size)
    }

    @Test
    fun appPause_keepingTheInput_dropsAudioAndKeepsTheTap() = runTest {
        val capture = engine()
        capture.opened(request(pause = PauseBehavior.KEEP_INPUT))
        capture.start()
        capture.pause()
        platform.block(block(SECOND))
        assertEquals(0, platform.removed)
        capture.resume()
        platform.block(block(2 * SECOND))

        assertEquals(listOf("7:480:${2 * SECOND}"), sink.audio)
    }

    @Test
    fun interruption_isReported_andResumingItMeasuresTheGap() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        platform.block(block(SECOND))
        interruption(AVAudioSessionInterruptionTypeBegan)
        port.instances.single().stop()
        interruption(AVAudioSessionInterruptionTypeEnded, AVAudioSessionInterruptionOptionShouldResume)
        assertEquals(EngineCallResult.Success, capture.resume())
        assertTrue(port.instances.single().isRunning)
        platform.block(block(2 * SECOND))

        assertEquals(
            listOf(
                EngineEvent.FirstAudio,
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)),
                EngineEvent.InterruptionEnded(true),
                EngineEvent.FirstAudio,
            ),
            sink.events,
        )
        assertEquals(listOf(0L, 47_520L), sink.gaps)
    }

    @Test
    fun anAppPauseAroundAnInterruption_countsNothingAsLost() = runTest {
        for (pause in listOf(PauseBehavior.RELEASE_INPUT, PauseBehavior.KEEP_INPUT)) {
            val sink = SinkFake()
            val capture = engine()
            assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(pause = pause), 7), sink))
            capture.start()
            platform.block(block(SECOND))
            capture.pause()
            interruption(AVAudioSessionInterruptionTypeBegan)
            interruption(AVAudioSessionInterruptionTypeEnded)
            assertEquals(EngineCallResult.Success, capture.resume())
            platform.block(block(9 * SECOND))

            assertEquals(listOf(0L, 0L), sink.gaps)
            capture.close()
        }
    }

    @Test
    fun startAfterAnInterruption_reactivatesTheSession() = runTest {
        val capture = engine()
        capture.opened()
        interruption(AVAudioSessionInterruptionTypeBegan)
        interruption(AVAudioSessionInterruptionTypeEnded)
        control.log.clear()
        assertEquals(EngineCallResult.Success, capture.start())

        assertTrue("activate" in control.log, control.log.toString())
    }

    @Test
    fun devices_followTheRouteWhileCollected_withNoCaptureOpen() = runTest {
        val capture = engine()
        assertEquals(1, capture.devices.value.size)
        val watcher = CoroutineScope(UnconfinedTestDispatcher(testScheduler)).launch { capture.devices.collect {} }
        platform.ports = platform.ports + device("usb", InputKind.USB)
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

        assertEquals(2, capture.devices.value.size)
        watcher.cancel()
        // Nothing watches the route once the collector is gone.
        platform.ports = platform.ports.dropLast(1)
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        assertEquals(2, capture.devices.value.size)
    }

    @Test
    fun microphoneModeChange_isReportedOnce() = runTest {
        val capture = AvEngineCapture(
            newAudioSessionCoordinator(control, center),
            newAudioEngineHost(port),
            platform,
            true,
            StandardTestDispatcher(testScheduler),
        )
        // The system applies a microphone mode to voice-processing audio only.
        capture.opened(request(ProcessingRequest(noiseSuppression = Toggle.ON, echoCancellation = Toggle.ON)))
        sink.events.clear()
        platform.mode = SystemMicrophoneMode.VOICE_ISOLATION
        testScheduler.advanceTimeBy(3_500)
        testScheduler.runCurrent()

        val changed = assertIs<EngineEvent.ProcessingChanged>(sink.events.single())
        assertEquals(Applied.ON, changed.applied.voiceIsolation)
        capture.close()
    }

    @Test
    fun nothingReachesTheSinkAfterStop() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        capture.stop()
        interruption(AVAudioSessionInterruptionTypeBegan)
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

        assertEquals(emptyList(), sink.events)
    }

    @Test
    fun jitterBelowOneBuffer_andAnOutputOnlyRouteChange_areNothing() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        platform.block(block(SECOND))
        port.changed()
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        platform.block(block(SECOND + 15_000_000))

        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio, EngineEvent.FirstAudio), sink.events)
        assertEquals(listOf(0L, 0L), sink.gaps)
    }

    @Test
    fun aRefusedRestart_isRetriedOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (refusals in listOf(1, 2)) {
            val sink = SinkFake()
            val capture = AvEngineCapture(
                newAudioSessionCoordinator(control, center),
                newAudioEngineHost(port),
                platform,
                true,
                dispatcher,
            )
            assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(), 7), sink))
            capture.start()
            val instance = port.instances.last()
            instance.stop()
            instance.refuseStarts = refusals
            port.changed()
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()

            assertEquals(refusals == 1, instance.isRunning)
            assertEquals(refusals == 2, EngineEvent.Died(null) in sink.events)
            capture.close()
        }
    }

    @Test
    fun aTapThatFailsOnAConfigurationChange_isInstalledAgainOrTheInputDies() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (stillBroken in listOf(false, true)) {
            val sink = SinkFake()
            val capture = AvEngineCapture(
                newAudioSessionCoordinator(control, center),
                newAudioEngineHost(port),
                platform,
                true,
                dispatcher,
            )
            assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(), 7), sink))
            capture.start()
            platform.block(block(SECOND))
            platform.broken = true
            port.changed()
            platform.broken = stillBroken
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            platform.block(block(2 * SECOND))

            assertEquals(if (stillBroken) 1 else 2, sink.audio.size)
            assertEquals(if (stillBroken) 1 else 0, sink.events.count { it == EngineEvent.Died(null) })
            if (!stillBroken) assertTrue(port.instances.last().isRunning)
            capture.close()
            platform.broken = false
        }
    }

    @Test
    fun aFailureDuringAnInterruption_waitsForTheResume() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // A restart the inactive session refuses, and a tap that cannot be installed.
        for (brokenTap in listOf(false, true)) {
            val sink = SinkFake()
            val capture = AvEngineCapture(
                newAudioSessionCoordinator(control, center),
                newAudioEngineHost(port),
                platform,
                true,
                dispatcher,
            )
            assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(), 7), sink))
            capture.start()
            platform.block(block(SECOND))
            interruption(AVAudioSessionInterruptionTypeBegan)
            val instance = port.instances.last()
            instance.stop()
            if (brokenTap) platform.broken = true else instance.refuseStarts = 1
            port.changed()
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            assertTrue(sink.events.none { it is EngineEvent.Died })

            platform.broken = false
            interruption(AVAudioSessionInterruptionTypeEnded)
            assertEquals(EngineCallResult.Success, capture.resume())
            platform.block(block(2 * SECOND))

            assertEquals(2, sink.audio.size, "brokenTap $brokenTap")
            assertTrue(port.instances.last().isRunning)
            assertTrue(sink.events.none { it is EngineEvent.Died })
            capture.close()
        }
    }

    @Test
    fun aTapThatStillFailsOnResume_failsTheResumeAndLeavesNoHold() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        interruption(AVAudioSessionInterruptionTypeBegan)
        platform.broken = true
        port.changed()
        interruption(AVAudioSessionInterruptionTypeEnded)
        control.log.clear()

        assertIs<EngineCallResult.Failure>(capture.resume())
        assertTrue(sink.events.none { it is EngineEvent.Died })
        assertTrue("restore" in control.log, control.log.toString())
    }

    @Test
    fun aChannelCountThatDropped_isDeliveredAsItIs() = runTest {
        platform.channels = 2
        val capture = engine()
        capture.opened(
            RecordingRequest(
                outputs = request().outputs,
                format = io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat(channelCount = 2),
            ),
        )
        capture.start()
        platform.channels = 1
        port.changed()
        platform.block(block(1_000L))

        assertTrue(sink.events.none { it is EngineEvent.Died }, sink.events.toString())
        // The recorder converts it to the recording's channels, as on every platform.
        assertEquals(listOf(1), sink.channelCounts)
    }

    @Test
    fun aBufferThatCannotBeConverted_isReportedAsLostByTheNextBlock() {
        val blocks = mutableListOf<CaptureBlock>()
        var refuse = false
        val delivery = TapDelivery(sampleRate = 48_000, channelCount = 1, inputSampleRate = 24_000) {
            if (refuse) error("the sink broke")
            blocks += it
        }
        delivery.deliver(240, 1L) { error("no conversion") }
        refuse = true
        delivery.deliver(240, 2L) { FloatArray(480) }
        refuse = false
        delivery.deliver(240, 3L) { FloatArray(480) }
        delivery.deliver(240, 4L) { FloatArray(480) }

        assertEquals(listOf(960L, 0L), blocks.map { it.lostFrames })
    }

    @Test
    fun routeChange_reportsTheNewInputAndTheLossOfTheChosenOne() = runTest {
        platform.ports = platform.ports + device("usb", InputKind.USB)
        platform.current = platform.ports.last()
        val capture = engine()
        capture.opened(request(sources = AudioSources.microphone(InputSelection.PreferWired)))
        platform.ports = platform.ports.dropLast(1)
        platform.current = platform.ports.single()
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

        assertEquals(EngineEvent.DeviceLost, sink.events[0])
        assertEquals(AudioDeviceId("mic"), assertIs<EngineEvent.InputChanged>(sink.events[1]).input.device?.id)
        assertEquals(1, capture.devices.value.size)
    }

    @Test
    fun mediaServicesReset_diesOnce() = runTest {
        val capture = engine()
        capture.opened()
        capture.start()
        port.reset()
        platform.block(block(SECOND))

        assertEquals(listOf<EngineEvent>(EngineEvent.Died(null)), sink.events)
        assertEquals(emptyList(), sink.audio)
        capture.close()
        assertNull(capture.devices.value.firstOrNull { it.kind == InputKind.OTHER })
    }

    private val mic = device("mic", InputKind.BUILT_IN)
    private val jack = device("jack", InputKind.WIRED_HEADSET)
    private val usb = device("usb", InputKind.USB)
    private val bt = device("bt", InputKind.BLUETOOTH_SCO)

    private fun routeTo(current: AudioDeviceInfo, vararg present: AudioDeviceInfo) {
        platform.ports = present.toList()
        platform.current = current
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
    }

    private fun preferred(): List<String> = control.log.filter { it.startsWith("prefer ") }

    private fun headset(vararg priority: HeadsetKind): RecordingRequest = request(
        sources = AudioSources.microphone(
            if (priority.isEmpty()) {
                InputSelection.ConnectedHeadset()
            } else {
                InputSelection.ConnectedHeadset(priority.toList())
            },
        ),
    )

    @Test
    fun followedHeadset_allowsHandsFreeFromTheStartAndRecordsFromThePhoneWithoutOne() = runTest {
        engine().opened(headset())

        assertEquals(true, control.lastOptions?.bluetoothHfp)
        assertEquals(true, control.lastOptions?.bluetoothHighQualityRecording)
        assertEquals(listOf("prefer mic"), preferred())
    }

    @Test
    fun followedHeadset_withoutBluetoothInTheListLeavesTheSessionAsBefore() = runTest {
        platform.ports = listOf(mic, bt)

        engine().opened(headset(HeadsetKind.WIRED, HeadsetKind.USB))

        assertEquals(false, control.lastOptions?.bluetoothHfp)
        assertEquals(listOf("prefer mic"), preferred())
    }

    @Test
    fun followedHeadset_movesWithArrivalsAndRemovalsAndLosesNothing() = runTest {
        val engine: AvEngineCapture = engine()
        engine.opened(headset())
        engine.start()

        routeTo(bt, mic, bt)
        routeTo(bt, mic, bt, usb)
        routeTo(usb, mic, bt, usb)
        routeTo(usb, mic, bt, usb, jack)
        routeTo(jack, mic, bt, usb, jack)
        routeTo(bt, mic, bt)
        routeTo(mic, mic)

        assertEquals(listOf("prefer mic", "prefer bt", "prefer usb", "prefer jack", "prefer bt", "prefer mic"), preferred())
        assertTrue(EngineEvent.DeviceLost !in sink.events)
        assertEquals(
            listOf("bt", "usb", "jack", "bt", "mic"),
            sink.events.filterIsInstance<EngineEvent.InputChanged>().map { it.input.device?.id?.value },
        )
    }

    @Test
    fun followedHeadset_thatStaysKeepsTheOneInUseUntilItLeaves() = runTest {
        val engine: AvEngineCapture = engine()
        engine.opened(
            request(
                sources = AudioSources.microphone(
                    InputSelection.ConnectedHeadset(switching = HeadsetSwitching.STAY_WITH_CURRENT),
                ),
            ),
        )
        engine.start()

        routeTo(bt, mic, bt)
        // The system moves to the new arrival by itself: the headset in use is asked for again, once.
        routeTo(jack, mic, bt, jack)
        routeTo(bt, mic, bt, jack)
        engine.pause()
        engine.resume()
        assertEquals("prefer bt", preferred().last())
        routeTo(jack, mic, jack)

        assertEquals(
            listOf("prefer mic", "prefer bt", "prefer bt", "prefer bt", "prefer jack"),
            preferred().filter { it != "prefer null" },
        )
    }

    @Test
    fun followedHeadset_repeatsItsWishOnceWhereTheSystemRecordsFromAnotherPort() = runTest {
        platform.ports = listOf(mic, jack)
        val engine: AvEngineCapture = engine()
        engine.opened(headset())

        routeTo(bt, mic, jack, bt)
        routeTo(bt, mic, jack, bt)

        assertEquals(listOf("prefer jack", "prefer jack"), preferred())
    }

    @Test
    fun followedHeadset_takesBluetoothFirstWhereAskedTo() = runTest {
        platform.ports = listOf(mic, jack)
        engine().opened(headset(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED))

        routeTo(jack, mic, jack, bt)

        assertEquals(listOf("prefer jack", "prefer bt"), preferred())
    }

    @Test
    fun followedHeadset_isRefusedWhereTheSessionIsTheApps() = runTest {
        platform.categoryOk = true

        val error: RecorderError = engine(manages = false).refusal(headset())

        assertEquals(
            UnsupportedCode.COMBINATION_NOT_OFFERED,
            assertIs<RecorderError.InputUnavailable>(error).reason?.code,
        )
        assertEquals(Support.Supported, engine().support(headset()).input)
    }


    @Test
    fun followedHeadset_movesNoPreferenceAfterAStopOrAReleasingPause() = runTest {
        val engine: AvEngineCapture = engine()
        engine.opened(headset())
        engine.start()

        engine.pause()
        routeTo(jack, mic, jack)
        assertEquals(listOf("prefer mic"), preferred().filter { it != "prefer null" })
        engine.resume()
        assertEquals("prefer jack", preferred().last())

        engine.stop()
        val asked: Int = preferred().size
        routeTo(usb, mic, usb)
        assertEquals(asked, preferred().size)
        engine.close()
    }

    @Test
    fun followedHeadset_releasesTheSessionWhereAStopOrAPauseComesInTheMiddleOfAMove() = runTest {
        for (cut in listOf<(AvEngineCapture) -> Unit>({ it.stop() }, { it.pause() })) {
            control.log.clear()
            platform.ports = listOf(mic)
            platform.current = mic
            val engine: AvEngineCapture = engine()
            engine.opened(headset())
            engine.start()
            control.onPrefer = {
                control.onPrefer = {}
                cut(engine)
            }

            routeTo(jack, mic, jack)

            assertTrue("deactivate" in control.log)
            assertEquals(listOf("prefer mic", "prefer jack"), preferred().filter { it != "prefer null" })
            engine.close()
        }
    }
}
