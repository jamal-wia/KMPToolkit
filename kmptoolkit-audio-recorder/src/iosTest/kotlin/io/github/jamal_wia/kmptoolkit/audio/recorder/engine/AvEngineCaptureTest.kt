@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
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
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class Control : AudioSessionControl {
    val log: MutableList<String> = mutableListOf()
    override fun snapshot(): SessionSnapshot = SessionSnapshot(null, null, 0u)
    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        log += "configure $category $mode hfp=${options.bluetoothHfp}"
    }
    override fun activate() { log += "activate" }
    override fun deactivate() { log += "deactivate" }
    override fun restore(snapshot: SessionSnapshot) { log += "restore" }
    override fun setPreferredInput(port: String?) { log += "prefer $port" }
}

internal class Instance : AudioEngineInstance {
    override val engine: AVAudioEngine? = null
    override var isRunning: Boolean = false
    var voice: Boolean = false
    override fun setVoiceProcessing(enabled: Boolean) { voice = enabled }
    override fun start() { isRunning = true }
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
    var granted: PermissionState = PermissionState.Granted
    var ports: List<AudioDeviceInfo> = listOf(device("mic", InputKind.BUILT_IN))
    var current: AudioDeviceInfo? = ports.first()
    var categoryOk: Boolean = true
    var mode: SystemMicrophoneMode? = SystemMicrophoneMode.Standard
    var channels: Int = 1
    var broken: Boolean = false
    var taps: Int = 0
    var removed: Int = 0
    var block: (CaptureBlock) -> Unit = {}
    var gain: Boolean? = null

    override fun permission(): PermissionState = granted
    override fun inputs(): List<AudioDeviceInfo> = ports
    override fun currentInput(): AudioDeviceInfo? = current
    override fun categoryAllowsRecording(): Boolean = categoryOk
    override fun microphoneMode(): SystemMicrophoneMode? = mode
    override fun installTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        channelCount: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap {
        if (broken) throw AudioEngineException("no input")
        if (channelCount > channels) throw UnsupportedChannelCount(channels)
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
    val events: MutableList<EngineEvent> = mutableListOf()
    val audio: MutableList<String> = mutableListOf()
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
    ) { audio += "$generation:$frames:$captureTimeNanos" }
    override fun onEvent(generation: Long, track: Int, event: EngineEvent) { events += event }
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
        pause: PauseBehavior = PauseBehavior.ReleaseInput,
    ): RecordingRequest = RecordingRequest(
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
    fun open_holdsAMeasurementInputSessionAndTapsWithoutDelivering() = runTest {
        val opened = engine().opened()

        assertEquals("configure PLAY_AND_RECORD MEASUREMENT hfp=false", control.log.first())
        assertEquals(44_100, opened.format.deviceSampleRate)
        assertNull(opened.format.resampledFrom)
        assertEquals(AudioDeviceId("mic"), opened.input?.device?.id)
        assertEquals(Applied.Off, opened.processing.echoCancellation)
        platform.block(block(0))
        assertEquals(emptyList(), sink.audio)
    }

    @Test
    fun refusals_leaveNoSessionHoldBehind() = runTest {
        platform.granted = PermissionState.Denied
        assertEquals(RecorderError.PermissionDenied, engine().refusal())
        platform.granted = PermissionState.Granted
        platform.broken = true
        assertIs<RecorderError.EngineFailure>(engine().refusal())
        assertEquals("restore", control.log.last { it == "restore" || it == "activate" })
        platform.broken = false
        val stereo = RecordingRequest(
            outputs = request().outputs,
            format = io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat(channelCount = 2),
        )
        assertIs<RecorderError.UnsupportedFormat>(engine().refusal(stereo))
        val echoOnly = engine().refusal(request(ProcessingRequest(echoCancellation = Toggle.On)))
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
        val opened = engine().opened(request(ProcessingRequest.VoiceCommunication))

        assertEquals("configure PLAY_AND_RECORD VOICE_CHAT hfp=false", control.log.first())
        assertEquals(true, platform.gain)
        assertEquals(Applied.On, opened.processing.echoCancellation)
        assertEquals(Applied.On, opened.processing.gainControl)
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
        assertEquals(EngineEvent.Restarted(47_520), sink.events.last())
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
        capture.opened(request(pause = PauseBehavior.KeepInput))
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
                EngineEvent.Restarted(47_520),
            ),
            sink.events,
        )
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
}
