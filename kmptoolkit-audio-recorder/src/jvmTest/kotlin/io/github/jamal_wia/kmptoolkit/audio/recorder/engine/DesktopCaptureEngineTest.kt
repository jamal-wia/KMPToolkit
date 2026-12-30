@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.PerTrackRates
import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnavailableEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.request
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.runTest
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionRules
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

private class Recorded(
    val track: Int,
    val samples: List<Float>,
    val precision: CapturePrecision,
    val gapFrames: Long = 0,
)

/** Both clocks of a test, which only move when it says so. */
private class TestClocks : DesktopClocks {
    private var wall: Long = 0
    private var monotonic: Long = 0

    override fun wallMillis(): Long = wall

    override fun monotonicNanos(): Long = monotonic

    /** Time passes on both clocks, as it does for a running computer and, on Windows, a sleeping one. */
    fun pass(seconds: Int) {
        wall += seconds * 1_000L
        monotonic += seconds * 1_000_000_000L
    }

    /** A sleep on macOS or Linux: only the wall clock moves. */
    fun sleepOnUnix(seconds: Int) {
        wall += seconds * 1_000L
    }
}

private class Sink : EngineSink {
    val audio: MutableList<Recorded> = mutableListOf()
    val events: MutableList<Pair<Int, EngineEvent>> = mutableListOf()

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
        val samples: List<Float> = buffer.copyOfRange(offset, offset + frames * channelCount).toList()
        audio += Recorded(track, samples, precision, platformGapFrames)
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        events += track to event
    }

    fun kinds(): List<EngineEvent> = events.map { it.second }
}

class DesktopCaptureEngineTest {

    private val host = FakeDesktopAudioHost()
    private val sink = Sink()
    private val clocks = TestClocks()

    private fun engine(of: FakeDesktopAudioHost = host) =
        DesktopCaptureEngine(of, UnavailableEncoderPort, DesktopMonitor(of), EmptyCoroutineContext, clocks = clocks)

    private fun raw(format: CaptureFormat, sources: AudioSources = AudioSources.microphone()) = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput()),
        sources = sources,
        format = format,
    )

    private suspend fun AudioInputEngine.opened(request: RecordingRequest = request(files = emptyList())) =
        assertIs<EngineOpenResult.Opened>(open(EngineOpenSpec(request, 1), sink))

    private suspend fun AudioInputEngine.refused(request: RecordingRequest = request(files = emptyList())) =
        assertIs<EngineOpenResult.Refused>(open(EngineOpenSpec(request, 1), sink)).error

    @Test
    fun `microphone is opened as float on the default device and delivers after start`() = runTest {
        val engine = engine()
        val opened = engine.opened()

        val stream = host.captures.single()
        assertEquals(DesktopStreamFormat(16_000, 1, DesktopSampleFormat.FLOAT32), stream.request.format)
        assertNull(stream.request.deviceId)
        assertTrue(!stream.running)
        assertEquals(CapturePrecision.FLOAT32, opened.format.capturePrecision)

        engine.start()
        assertTrue(stream.running)
        stream.deliver(0.5f, -0.25f)
        stream.deliver(0.125f)

        assertContentEquals(listOf(0.5f, -0.25f, 0.125f), sink.audio.flatMap { it.samples })
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), sink.kinds())
    }

    @Test
    fun `the input reported is the one the system connected the default choice to`() = runTest {
        host.devices.value = listOf(
            DesktopDevice("mic", "Mic", isInput = true, isOutput = false, isDefaultInput = true),
            DesktopDevice("usb", "USB mic", isInput = true, isOutput = false),
        )
        host.connected = "usb"

        val opened = engine().opened()

        assertEquals("usb", opened.input?.device?.id?.value)
    }

    @Test
    fun `a 16 bit line is reported as such`() = runTest {
        host.granted = { DesktopStreamFormat(it.sampleRate, it.channelCount, DesktopSampleFormat.INT16) }
        val engine = engine()

        assertEquals(CapturePrecision.INT16, engine.opened().format.capturePrecision)
        engine.start()
        host.captures.single().deliver(0.5f)

        assertEquals(CapturePrecision.INT16, sink.audio.single().precision)
    }

    @Test
    fun `another rate than asked is refused and the line closed`() = runTest {
        host.granted = { DesktopStreamFormat(44_100, it.channelCount, it.sampleFormat) }

        val strict = CaptureFormat(sampleRate = 16_000, rateConversion = RateConversion.PLATFORM_ONLY)

        assertIs<RecorderError.UnsupportedFormat>(engine().refused(raw(strict)))
        assertTrue(host.captures.last().closed)
    }

    @Test
    fun `another channel count than asked is delivered as it is and named`() = runTest {
        host.granted = { DesktopStreamFormat(it.sampleRate, 2, it.sampleFormat) }
        val engine = engine()

        val opened = engine.opened()
        engine.start()
        host.captures.single().deliver(0.5f, 0.25f)

        assertEquals(2, opened.format.deviceChannelCount)
        assertContentEquals(listOf(0.5f, 0.25f), sink.audio.single().samples)
    }

    @Test
    fun `a device that only runs at another rate is converted when the request allows it`() = runTest {
        host.rates = setOf(48_000)
        val format = CaptureFormat(sampleRate = 16_000, rateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER)

        val opened = engine().opened(raw(format))

        assertEquals(48_000, opened.format.resampledFrom)
        assertEquals(48_000, host.captures.single().format.sampleRate)
    }

    @Test
    fun `a host that answers with its own rate is converted when the request allows it`() = runTest {
        host.granted = { DesktopStreamFormat(44_100, it.channelCount, it.sampleFormat) }
        val format = CaptureFormat(sampleRate = 16_000, rateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER)

        assertEquals(44_100, engine().opened(raw(format)).format.resampledFrom)
    }

    @Test
    fun `two sources name the rate of each track`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        native.granted = { DesktopStreamFormat(48_000, it.channelCount, it.sampleFormat) }
        val engine = engine(native)
        val format = CaptureFormat(sampleRate = 16_000, rateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER)
        val sources = AudioSources.combined(
            AudioSources.microphone(),
            AudioSources.deviceAudio(DeviceAudioScope.System),
            TrackLayout.Separate,
        )

        engine.opened(raw(format, sources))

        assertEquals(listOf<Int?>(48_000, 48_000), (engine as PerTrackRates).trackRates)
    }

    @Test
    fun `every host failure of open has its recorder error`() = runTest {
        val runtimeMissing = Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)
        val expected: Map<DesktopAudioError, (RecorderError) -> Boolean> = mapOf(
            DesktopAudioError.UNSUPPORTED_RUNTIME to { it == RecorderError.UnsupportedSource(runtimeMissing) },
            DesktopAudioError.DEVICE_NOT_FOUND to {
                it == RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
            },
            DesktopAudioError.UNSUPPORTED_FORMAT to { it is RecorderError.UnsupportedFormat },
            DesktopAudioError.BUSY to { it == RecorderError.StartRefused(StartRefusal.BUSY) },
            DesktopAudioError.PERMISSION_DENIED to { it == RecorderError.PermissionDenied },
            DesktopAudioError.DEVICE_LOST to { it == RecorderError.InputUnavailable(null) },
            DesktopAudioError.FAILED to {
                it is RecorderError.EngineFailure && it.operation == RecorderOperation.PREPARE
            },
            DesktopAudioError.PLATFORM_CANNOT to {
                it == RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
            },
        )
        assertEquals(DesktopAudioError.entries.toSet(), expected.keys)
        for ((failure, matches) in expected) {
            host.openFailure = failure
            val error = engine().refused()
            assertTrue(matches(error), "$failure gave $error")
        }
    }

    @Test
    fun `processing that was asked for is refused before anything is opened`() = runTest {
        val asked = RecordingRequest(
            outputs = request(files = emptyList()).outputs,
            processing = ProcessingRequest.VoiceCommunicationStrict,
        )

        val error = assertIs<RecorderError.UnsupportedProcessing>(engine().refused(asked))

        assertEquals(ProcessingFeature.NOISE_SUPPRESSION, error.feature)
        assertTrue(host.captures.isEmpty())
        val report = engine().support(asked)
        assertTrue(report.processing.values.all { it is Support.No })
    }

    @Test
    fun `the default line is the one signal desktop offers by name`() = runTest {
        val signals = engine().support(request(files = emptyList())).inputSignals

        assertEquals(Support.Supported, signals[InputSignal.STANDARD])
        assertIs<Support.No>(signals[InputSignal.RAW])
        assertIs<Support.No>(signals[InputSignal.SPEECH])
    }

    @Test
    fun `java sound has neither device audio nor a choice by kind`() = runTest {
        val scoped = request(files = emptyList(), sources = AudioSources.deviceAudio(DeviceAudioScope.System))
        assertIs<RecorderError.UnsupportedSource>(engine().refused(scoped))
        for (selection in listOf(
            InputSelection.BuiltIn,
            InputSelection.PreferWired,
            InputSelection.BluetoothHeadset(),
            InputSelection.BuiltInWithBluetoothOutput,
        )) {
            val chosen = request(files = emptyList(), sources = AudioSources.microphone(selection))
            assertIs<RecorderError.InputUnavailable>(engine().refused(chosen), "$selection")
        }
        assertTrue(host.captures.isEmpty())
    }

    @Test
    fun `a named device is opened by its id and named in the input`() = runTest {
        host.devices.value = listOf(DesktopDevice("usb", "USB Mic", isInput = true, isOutput = false))
        val engine = engine()
        val chosen = request(
            files = emptyList(),
            sources = AudioSources.microphone(InputSelection.Device(AudioDeviceId("usb"))),
        )

        val opened = engine.opened(chosen)

        assertEquals("usb", host.captures.single().request.deviceId)
        assertEquals("USB Mic", opened.input?.device?.name)
        assertEquals(Support.Supported, engine.support(chosen).input)
        assertEquals(listOf("usb"), engine.devices.value.map { it.id.value })
    }

    @Test
    fun `a native host records the chosen device audio beside the microphone`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        val engine = engine(native)
        val combined = request(
            files = emptyList(),
            sources = AudioSources.combined(
                AudioSources.microphone(),
                AudioSources.deviceAudio(DeviceAudioScope.Process(42, includeChildren = false)),
                TrackLayout.Separate,
            ),
        )

        engine.opened(combined)
        engine.start()
        native.captures[1].deliver(0.5f)

        val target = assertIs<DesktopDeviceAudioTarget.OtherProcess>(native.targets.single())
        assertEquals(42L, target.pid)
        assertFalse(target.includeChildren)
        assertEquals(1, sink.audio.single().track)
    }

    @Test
    fun `a pause that releases the input closes it and resume opens it again`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()

        engine.pause()
        assertTrue(host.captures.single().closed)
        host.captures.single().deliver(1f)
        assertEquals(EngineCallResult.Success, engine.resume())
        host.captures[1].deliver(0.5f)

        assertTrue(host.captures[1].running)
        assertContentEquals(listOf(0.5f), sink.audio.flatMap { it.samples })
    }

    @Test
    fun `a pause that keeps the input drops what arrives meanwhile`() = runTest {
        val engine = engine()
        engine.opened(request(files = emptyList(), pause = PauseBehavior.KEEP_INPUT))
        engine.start()
        val stream = host.captures.single()

        engine.pause()
        stream.deliver(1f)
        engine.resume()
        stream.deliver(0.5f)

        assertTrue(stream.running)
        assertContentEquals(listOf(0.5f), sink.audio.flatMap { it.samples })
    }

    @Test
    fun `the first buffer after a kept input resumes is reported as the first again`() = runTest {
        val engine = engine()
        engine.opened(request(files = emptyList(), pause = PauseBehavior.KEEP_INPUT))
        engine.start()
        val stream = host.captures.single()
        stream.deliver(0.5f)

        engine.pause()
        stream.deliver(1f)
        engine.resume()
        stream.deliver(0.5f)
        stream.deliver(0.5f)

        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio, EngineEvent.FirstAudio), sink.kinds())
    }

    @Test
    fun `the platform is opened on the engine's own context`() = runTest {
        val dispatched: MutableList<Boolean> = mutableListOf()
        var onContext = false
        val context = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                onContext = true
                block.run()
                onContext = false
            }
        }
        host.onOpenCapture = { dispatched += onContext }

        DesktopCaptureEngine(host, UnavailableEncoderPort, DesktopMonitor(host), context, clocks = clocks).opened()

        assertEquals(listOf(true), dispatched)
    }

    @Test
    fun `a replacement that delivers another sample precision is taken`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val dead = host.captures.single()
        dead.deliver(0.5f)
        host.granted = { DesktopStreamFormat(it.sampleRate, it.channelCount, DesktopSampleFormat.INT16) }

        dead.die(DesktopAudioError.DEVICE_LOST)
        host.captures[1].deliver(0.25f)

        assertEquals(listOf(CapturePrecision.FLOAT32, CapturePrecision.INT16), sink.audio.map { it.precision })
    }

    /** Loses the device on a thread of its own and runs [meanwhile] while that thread is opening the replacement. */
    private fun whileReplacing(dead: FakeDesktopAudioHost.Capture, meanwhile: () -> Unit) {
        val entered: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val gate: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        host.onOpenCapture = {
            entered.put(Unit)
            checkNotNull(gate.poll(HANG_SECONDS, TimeUnit.SECONDS))
        }
        val dying = Thread { dead.die(DesktopAudioError.DEVICE_LOST) }
        dying.start()
        checkNotNull(entered.poll(HANG_SECONDS, TimeUnit.SECONDS))
        host.onOpenCapture = {}
        meanwhile()
        gate.put(Unit)
        dying.join()
    }

    @Test
    fun `a close while a lost device is being replaced leaves no line open`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val dead = host.captures.single()
        dead.deliver(0.5f)

        whileReplacing(dead) { engine.close() }

        assertEquals(2, host.captures.size)
        assertTrue(host.captures.all { it.closed })
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), sink.kinds())
    }

    @Test
    fun `a releasing pause while a lost device is being replaced leaves no line open`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val dead = host.captures.single()
        dead.deliver(0.5f)

        whileReplacing(dead) { engine.pause() }

        assertEquals(2, host.captures.size)
        assertTrue(host.captures.all { it.closed })
        assertEquals(EngineCallResult.Success, engine.resume())
        assertTrue(host.captures.last().running)
    }

    @Test
    fun `a second track that cannot be opened closes the first`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        native.deviceAudioFailure = DesktopAudioError.BUSY
        val combined = request(
            files = emptyList(),
            sources = AudioSources.combined(
                AudioSources.microphone(),
                AudioSources.deviceAudio(DeviceAudioScope.System),
                TrackLayout.Separate,
            ),
        )

        assertIs<RecorderError.StartRefused>(engine(native).refused(combined))

        assertTrue(native.captures.single().closed)
    }

    @Test
    fun `a host that offers processing is asked for it and read back`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        native.voice = setOf(
            DesktopVoiceFeature.NOISE_SUPPRESSION,
            DesktopVoiceFeature.ECHO_CANCELLATION,
            DesktopVoiceFeature.GAIN_CONTROL,
        )
        native.readBack = mapOf(
            DesktopVoiceFeature.NOISE_SUPPRESSION to true,
            DesktopVoiceFeature.VOICE_ISOLATION to false,
        )
        val asked = RecordingRequest(
            outputs = request(files = emptyList()).outputs,
            processing = ProcessingRequest.VoiceCommunicationStrict,
        )

        val opened = engine(native).opened(asked)

        assertEquals(native.voice, native.captures.single().request.voice)
        assertEquals(Applied.ON, opened.processing.noiseSuppression)
        assertEquals(Applied.UNKNOWN, opened.processing.echoCancellation)
        assertEquals(Applied.OFF, opened.processing.voiceIsolation)
        val report = engine(native).support(asked)
        assertEquals(Support.Supported, report.processing[ProcessingFeature.ECHO_CANCELLATION])
        assertIs<Support.No>(report.processing[ProcessingFeature.VOICE_ISOLATION])
    }

    @Test
    fun `processing that would switch on more than was asked is refused`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        native.voice = setOf(
            DesktopVoiceFeature.NOISE_SUPPRESSION,
            DesktopVoiceFeature.ECHO_CANCELLATION,
            DesktopVoiceFeature.GAIN_CONTROL,
        )
        native.tied = setOf(DesktopVoiceFeature.NOISE_SUPPRESSION, DesktopVoiceFeature.ECHO_CANCELLATION)
        val asked = RecordingRequest(
            outputs = request(files = emptyList()).outputs,
            processing = ProcessingRequest(noiseSuppression = Toggle.ON),
        )
        val notOffered = Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)

        val report = engine(native).support(asked)
        val error = engine(native).refused(asked)

        assertEquals(Support.No(notOffered), report.processing[ProcessingFeature.NOISE_SUPPRESSION])
        assertEquals(Support.Supported, report.processing[ProcessingFeature.ECHO_CANCELLATION])
        assertEquals(RecorderError.UnsupportedProcessing(ProcessingFeature.NOISE_SUPPRESSION, notOffered), error)
        assertTrue(native.captures.isEmpty())
    }

    @Test
    fun `permission and device audio are what the host says`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_WINDOWS)
        native.permissionNow = DesktopPermission.DENIED
        native.deviceAudio =
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.OS_VERSION_TOO_OLD, "10.0.20348")
        val scoped = request(files = emptyList(), sources = AudioSources.deviceAudio(DeviceAudioScope.ThisApp))

        val engine = engine(native)

        assertEquals(PermissionState.DENIED, engine.permission())
        val refused = assertIs<RecorderError.UnsupportedSource>(engine.refused(scoped))
        assertEquals(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, "10.0.20348"), refused.reason)
        assertTrue(native.captures.isEmpty())
    }

    @Test
    fun `a try the system turns down after an unknown answer names the version that would do`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_WINDOWS)
        native.deviceAudio = DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.UNKNOWN, "10.0.20348")
        native.deviceAudioFailure = DesktopAudioError.UNSUPPORTED_RUNTIME
        val scoped = request(files = emptyList(), sources = AudioSources.deviceAudio(DeviceAudioScope.ThisApp))

        val refused = assertIs<RecorderError.UnsupportedSource>(engine(native).refused(scoped))

        assertEquals(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, "10.0.20348"), refused.reason)
    }

    @Test
    fun `a stream the host moved or restarted itself is reported without reopening`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val stream = host.captures.single()
        val headset = DesktopDevice(
            "bt", "Headset", isInput = true, isOutput = true, kind = DesktopDeviceKind.BLUETOOTH,
        )

        stream.sink.onRouteChanged(headset)
        stream.sink.onRestarted(320)

        val changed = assertIs<EngineEvent.InputChanged>(sink.kinds()[0])
        assertEquals(InputKind.BLUETOOTH_SCO, changed.input.kind)
        assertEquals("Headset", changed.input.device?.name)
        assertEquals(EngineEvent.Restarted(320), sink.kinds()[1])
        assertEquals(1, host.captures.size)
    }

    @Test
    fun `nothing reaches the sink after stop`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val stream = host.captures.single()
        engine.stop()

        stream.deliver(1f)
        stream.die(DesktopAudioError.FAILED)
        engine.close()
        engine.close()

        assertTrue(sink.audio.isEmpty())
        assertTrue(sink.events.isEmpty())
        assertTrue(stream.closed)
    }

    @Test
    fun `two seconds of exact zeros are silence until sound arrives`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val stream = host.captures.single()
        val limit = 16_000 * SILENCE_HEURISTIC_SECONDS

        stream.zeros(limit - 1)
        assertTrue(sink.kinds().none { it is EngineEvent.Silenced })
        stream.zeros(1)
        stream.zeros(limit)
        assertEquals(listOf(true), sink.kinds().filterIsInstance<EngineEvent.Silenced>().map { it.silenced })
        stream.deliver(0.25f)
        stream.zeros(limit)

        assertEquals(listOf(true, false), sink.kinds().filterIsInstance<EngineEvent.Silenced>().map { it.silenced })
    }

    @Test
    fun `an input that was heard is never taken for silenced`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val stream = host.captures.single()

        stream.deliver(0.25f)
        stream.zeros(16_000 * SILENCE_HEURISTIC_SECONDS * 2)

        assertTrue(sink.kinds().none { it is EngineEvent.Silenced })
    }

    @Test
    fun `a lost device is replaced by the default one when the request follows the system`() = runTest {
        host.devices.value = listOf(DesktopDevice("usb", "USB Mic", isInput = true, isOutput = false))
        val engine = engine()
        engine.opened(
            request(
                files = emptyList(),
                sources = AudioSources.microphone(InputSelection.Device(AudioDeviceId("usb"))),
            ),
        )
        engine.start()
        val dead = host.captures.single()
        dead.deliver(0.5f)

        dead.die(DesktopAudioError.DEVICE_LOST)

        val fresh = host.captures[1]
        assertNull(fresh.request.deviceId)
        assertTrue(dead.closed)
        assertTrue(fresh.running)
        assertIs<EngineEvent.InputChanged>(sink.kinds()[1])
        assertEquals(EngineEvent.Restarted(0), sink.kinds()[2])
        fresh.deliver(0.25f)
        assertContentEquals(listOf(0.5f, 0.25f), sink.audio.flatMap { it.samples })
    }

    @Test
    fun `a lost device ends the input when the request says stop`() = runTest {
        val engine = engine()
        engine.opened(request(files = emptyList(), deviceLoss = DeviceLossPolicy.STOP))
        engine.start()

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertEquals(1, host.captures.size)
        assertEquals(listOf<EngineEvent>(EngineEvent.DeviceLost), sink.kinds())
    }

    @Test
    fun `a stream that never delivered is not reopened`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertEquals(1, host.captures.size)
        assertEquals(listOf<EngineEvent>(EngineEvent.Died(null)), sink.kinds())
    }

    @Test
    fun `a device that cannot be replaced, or a broken stream, is the end of the input`() = runTest {
        for (failure in listOf(DesktopAudioError.DEVICE_LOST, DesktopAudioError.FAILED)) {
            val engine = engine()
            sink.events.clear()
            host.openFailure = null
            engine.opened()
            engine.start()
            val stream = host.captures.last()
            stream.deliver(0.5f)
            host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND

            stream.die(failure)

            assertEquals(EngineEvent.Died(null), sink.kinds().last(), "$failure")
        }
    }

    @Test
    fun `processing that the running stream reads back later is reported once per change`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()
        val stream = host.captures.single()

        stream.applied.value = mapOf(DesktopVoiceFeature.ECHO_CANCELLATION to true)
        stream.applied.value = mapOf(DesktopVoiceFeature.ECHO_CANCELLATION to true)

        val changed = assertIs<EngineEvent.ProcessingChanged>(sink.kinds().single())
        assertEquals(Applied.ON, changed.applied.echoCancellation)
        engine.close()
        stream.applied.value = emptyMap()
        assertEquals(1, sink.events.size)
    }

    @Test
    fun `a stream that dies carries the platform's error code`() = runTest {
        val engine = engine()
        engine.opened()
        engine.start()

        host.captures.single().die(DesktopAudioError.FAILED, platformCode = -10_863)

        assertEquals(-10_863, assertIs<EngineEvent.Died>(sink.kinds().single()).platformCode)
    }

    private fun device(id: String, kind: DesktopDeviceKind, default: Boolean = false) =
        DesktopDevice(id, id, isInput = true, isOutput = false, kind = kind, isDefaultInput = default)

    private fun chosen(selection: InputSelection) =
        request(files = emptyList(), sources = AudioSources.microphone(selection))

    @Test
    fun `a native host resolves a choice by kind to a device`() = runTest {
        val cases: List<Pair<InputSelection, String?>> = listOf(
            InputSelection.BuiltIn to "builtin",
            InputSelection.BuiltInWithBluetoothOutput to "builtin",
            InputSelection.PreferWired to "usb",
            InputSelection.BluetoothHeadset() to "bt",
        )
        for ((selection, id) in cases) {
            val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
            native.devices.value = listOf(
                device("bt", DesktopDeviceKind.BLUETOOTH, default = true),
                device("builtin", DesktopDeviceKind.BUILT_IN),
                device("usb", DesktopDeviceKind.USB),
            )
            val engine = engine(native)

            assertEquals(Support.Supported, engine.support(chosen(selection)).input)
            engine.opened(chosen(selection))
            assertEquals(id, native.captures.single().request.deviceId)
        }
    }

    @Test
    fun `a kind no device has is refused, except a wired one that falls back to the default`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        native.devices.value = listOf(device("builtin", DesktopDeviceKind.BUILT_IN, default = true))
        val engine = engine(native)

        assertEquals(
            RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT)),
            engine.refused(chosen(InputSelection.BluetoothHeadset())),
        )
        engine.opened(chosen(InputSelection.PreferWired))
        assertNull(native.captures.single().request.deviceId)
    }

    private fun asleep(policy: InterruptionPolicy, sources: AudioSources = AudioSources.microphone()) =
        RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            sources = sources,
            format = CaptureFormat(16_000),
            interruption = policy,
        )

    private val suspended: EngineEvent =
        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = true))

    private fun interruptions(): List<EngineEvent> =
        sink.kinds().filter { it is EngineEvent.Interrupted || it is EngineEvent.InterruptionEnded }

    @Test
    fun `a suspension is an interruption that carries the time asleep as the gap`() = runTest {
        for (onBothClocks in listOf(false, true)) {
            sink.audio.clear()
            sink.events.clear()
            val engine = engine()
            engine.opened(asleep(InterruptionPolicy.CONTINUE))
            engine.start()
            val stream = host.captures.last()
            stream.zeros(160)
            if (onBothClocks) clocks.pass(60) else clocks.sleepOnUnix(60)

            stream.zeros(160)
            stream.zeros(160)

            assertEquals(listOf(suspended, EngineEvent.InterruptionEnded(shouldResume = true)), interruptions())
            assertEquals(listOf(0L, 60L * 16_000 - 160, 0L), sink.audio.map { it.gapFrames })
        }
    }

    @Test
    fun `under STOP nothing is delivered after a suspension`() = runTest {
        val engine = engine()
        engine.opened(asleep(InterruptionPolicy.STOP))
        engine.start()
        val stream = host.captures.single()
        stream.deliver(0.5f)
        clocks.sleepOnUnix(60)

        stream.deliver(0.25f)
        stream.deliver(0.125f)

        assertEquals(listOf(suspended), interruptions())
        assertContentEquals(listOf(0.5f), sink.audio.flatMap { it.samples })
    }

    @Test
    fun `a delivery that is only late is no suspension`() = runTest {
        val engine = engine()
        engine.opened(asleep(InterruptionPolicy.STOP))
        engine.start()
        val stream = host.captures.single()
        stream.deliver(0.5f)
        clocks.pass(SUSPENSION_SECONDS)

        stream.deliver(0.25f)

        assertEquals(emptyList(), interruptions())
        assertEquals(2, sink.audio.size)
    }

    @Test
    fun `a sleep during a pause is not told`() = runTest {
        for (behaviour in PauseBehavior.entries) {
            sink.events.clear()
            val engine = engine()
            engine.opened(RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput()), pause = behaviour))
            engine.start()
            host.captures.last().deliver(0.5f)
            engine.pause()
            clocks.sleepOnUnix(60)
            engine.resume()

            host.captures.last().deliver(0.25f)

            assertEquals(emptyList(), interruptions(), "$behaviour")
        }
    }

    @Test
    fun `time a restart of the host already told is not counted twice`() = runTest {
        val engine = engine()
        engine.opened(asleep(InterruptionPolicy.CONTINUE))
        engine.start()
        val stream = host.captures.single()
        stream.zeros(160)
        clocks.pass(60)
        stream.sink.onRestarted(59L * 16_000)

        stream.zeros(160)

        assertEquals(16_000L - 160, sink.audio.last().gapFrames)
    }

    @Test
    fun `one sleep is one interruption with a microphone and device audio`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        val engine = engine(native)
        engine.opened(
            asleep(
                InterruptionPolicy.CONTINUE,
                AudioSources.combined(
                    AudioSources.microphone(),
                    AudioSources.deviceAudio(DeviceAudioScope.System),
                    TrackLayout.Separate,
                ),
            ),
        )
        engine.start()
        val (microphone, device) = native.captures
        microphone.zeros(160)
        device.zeros(160)
        clocks.sleepOnUnix(60)

        microphone.zeros(160)
        device.zeros(160)

        assertEquals(listOf(suspended, EngineEvent.InterruptionEnded(shouldResume = true)), interruptions())
        assertEquals(listOf(60L * 16_000 - 160, 60L * 16_000), sink.audio.takeLast(2).map { it.gapFrames })
    }

    @Test
    fun `only the policy a desktop follows anyway is supported`() = runTest {
        val engine = engine()
        fun asked(policy: PlaybackPolicy?) =
            RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput()), playback = policy)

        assertEquals(Support.Supported, engine.support(asked(null)).playback)
        for (output in BuiltInOutput.entries) {
            for (others in OtherAppsAudio.entries) {
                val follows = output == BuiltInOutput.LOUDSPEAKER && others == OtherAppsAudio.MIX
                val answer = engine.support(asked(PlaybackPolicy(output, others))).playback
                assertEquals(follows, answer == Support.Supported, "$output $others")
            }
        }
    }

    @Test
    fun `the default output is reported and its changes told`() = runTest {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        fun output(kind: DesktopDeviceKind) =
            DesktopDevice("out", "Out", isInput = false, isOutput = true, kind = kind, isDefaultOutput = true)
        native.devices.value = listOf(output(DesktopDeviceKind.BUILT_IN))

        val opened = engine(native).opened()
        native.devices.value = listOf(output(DesktopDeviceKind.BLUETOOTH))

        assertEquals(AudioOutputKind.LOUDSPEAKER, opened.output)
        assertEquals(listOf<EngineEvent>(EngineEvent.OutputChanged(AudioOutputKind.BLUETOOTH)), sink.kinds())
    }

    private fun native(vararg present: DesktopDevice): FakeDesktopAudioHost =
        FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS).also { it.devices.value = present.toList() }

    private val builtin = device("builtin", DesktopDeviceKind.BUILT_IN, default = true)
    private val jack = device("jack", DesktopDeviceKind.WIRED)
    private val usbMic = device("usb", DesktopDeviceKind.USB)
    private val buds = device("bt", DesktopDeviceKind.BLUETOOTH)

    private fun following(priority: List<HeadsetKind> = HeadsetKind.entries) =
        chosen(InputSelection.ConnectedHeadset(priority))

    private fun FakeDesktopAudioHost.recording(): String? = captures.last { !it.closed }.request.deviceId

    @Test
    fun `a followed headset moves with arrivals and removals without ending or restarting the recording`() = runTest {
        val host = native(builtin)
        val engine = engine(host)
        engine.opened(following())
        engine.start()
        assertEquals("builtin", host.recording())

        host.devices.value = listOf(builtin, buds)
        assertEquals("bt", host.recording())
        host.devices.value = listOf(builtin, buds, usbMic, jack)
        assertEquals("jack", host.recording())
        host.devices.value = listOf(builtin, buds, usbMic)
        assertEquals("usb", host.recording())
        host.devices.value = listOf(builtin)

        assertEquals("builtin", host.recording())
        assertEquals(1, host.captures.count { it.running })
        assertEquals(1, host.captures.count { !it.closed })
        assertEquals(
            listOf("bt", "jack", "usb", "builtin"),
            sink.kinds().filterIsInstance<EngineEvent.InputChanged>().map { it.input.device?.id?.value },
        )
        assertFalse(EngineEvent.DeviceLost in sink.kinds())
    }

    @Test
    fun `a followed headset keeps to its order and ignores kinds that are not listed`() = runTest {
        val host = native(builtin, jack)
        val engine = engine(host)
        engine.opened(following(listOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED)))
        assertEquals("jack", host.recording())

        host.devices.value = listOf(builtin, jack, usbMic)
        assertEquals("jack", host.recording())
        host.devices.value = listOf(builtin, jack, usbMic, buds)
        assertEquals("bt", host.recording())
        host.devices.value = listOf(builtin, usbMic)

        assertEquals("builtin", host.recording())
    }

    @Test
    fun `a followed headset that stays moves only when it leaves`() = runTest {
        val host = native(builtin)
        val engine = engine(host)
        engine.opened(chosen(InputSelection.ConnectedHeadset(switching = HeadsetSwitching.STAY_WITH_CURRENT)))
        engine.start()

        host.devices.value = listOf(builtin, buds)
        assertEquals("bt", host.recording())
        host.devices.value = listOf(builtin, buds, jack)
        assertEquals("bt", host.recording())
        engine.pause()
        engine.resume()
        assertEquals("bt", host.recording())
        host.devices.value = listOf(builtin, jack, usbMic)

        assertEquals("jack", host.recording())
    }

    @Test
    fun `a dead followed device is replaced and the loss policy does not apply`() = runTest {
        val host = native(builtin, jack)
        val engine = engine(host)
        engine.opened(
            RecordingRequest(
                outputs = RecordingOutputs(stream = StreamOutput()),
                sources = AudioSources.microphone(InputSelection.ConnectedHeadset()),
                format = CaptureFormat(16_000),
                deviceLoss = DeviceLossPolicy.STOP,
            ),
        )
        engine.start()

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertEquals("builtin", host.recording())
        assertFalse(EngineEvent.DeviceLost in sink.kinds())
        assertTrue(sink.kinds().none { it is EngineEvent.Died })
    }

    @Test
    fun `a headset that cannot be opened leaves the current microphone recording`() = runTest {
        val host = native(builtin)
        val engine = engine(host)
        engine.opened(following())
        engine.start()

        host.openFailure = DesktopAudioError.FAILED
        host.devices.value = listOf(builtin, buds)

        assertEquals("builtin", host.recording())
        assertTrue(host.captures.single().running)
        assertTrue(sink.kinds().none { it is EngineEvent.InputChanged || it is EngineEvent.Died })
    }

    @Test
    fun `a headset that opens and will not start is given up and recording goes on`() = runTest {
        val host = native(builtin)
        val engine = engine(host)
        engine.opened(following())
        engine.start()

        host.startFailureFor = { id -> DesktopAudioError.FAILED.takeIf { id == "bt" } }
        host.devices.value = listOf(builtin, buds)

        assertEquals("builtin", host.captures.single { it.running }.request.deviceId)
        assertTrue(sink.kinds().none { it is EngineEvent.Died })
    }

    @Test
    fun `a releasing pause follows the headsets when it resumes and nothing opens meanwhile`() = runTest {
        val host = native(builtin, jack)
        val engine = engine(host)
        engine.opened(following())
        engine.start()
        engine.pause()

        host.devices.value = listOf(builtin)
        assertEquals(1, host.captures.size)
        engine.resume()

        assertEquals("builtin", host.recording())
        engine.close()
        host.devices.value = listOf(builtin, jack)
        assertTrue(host.captures.all { it.closed })
    }

    @Test
    fun `java sound cannot follow a headset`() = runTest {
        val refusal = Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)

        assertEquals(Support.No(refusal), engine().support(following()).input)
        assertEquals(RecorderError.InputUnavailable(refusal), engine().refused(following()))
    }


    @Test
    fun `a stop, a close or a releasing pause in the middle of a switch leaves no stream running`() = runTest {
        val cuts: List<Pair<String, (AudioInputEngine) -> Unit>> = listOf(
            "stop" to { it.stop() },
            "close" to { it.close() },
            "pause" to { it.pause() },
        )
        for ((name, cut) in cuts) {
            val host = native(builtin)
            val engine = engine(host)
            engine.opened(following())
            engine.start()
            host.onOpenCapture = {
                host.onOpenCapture = {}
                cut(engine)
            }

            host.devices.value = listOf(builtin, jack)

            assertEquals(2, host.captures.size, name)
            assertTrue(host.captures.none { it.running }, name)
            // A stop keeps the streams open until the close.
            engine.close()
            assertTrue(host.captures.all { it.closed }, name)
        }
    }

    private fun usbMicrophones() {
        host.devices.value = listOf(
            DesktopDevice("mic", "Mic", isInput = true, isOutput = false, isDefaultInput = true),
            DesktopDevice("usb", "USB mic", isInput = true, isOutput = false),
        )
    }

    private fun ruled(
        rules: InterruptionRules,
        selection: InputSelection = InputSelection.SystemDefault,
        pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
        start: InputStart? = null,
    ) = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput()),
        sources = if (start == null) {
            AudioSources.microphone(selection)
        } else {
            AudioSources.microphone(selection, start)
        },
        format = CaptureFormat(16_000),
        interruptions = rules,
        pause = pause,
    )

    @Test
    fun `a suspension under a pausing rule is told and costs no gap once resumed`() = runTest {
        val engine = engine()
        engine.opened(ruled(InterruptionRules(audioTaken = InterruptionAction.PAUSE)))
        engine.start()
        host.captures.single().zeros(160)
        clocks.sleepOnUnix(60)
        host.captures.single().zeros(160)
        assertEquals(listOf(suspended), interruptions().take(1))

        engine.pause()
        engine.resume()
        host.captures.last().zeros(160)

        assertEquals(0L, sink.audio.last().gapFrames)
    }

    @Test
    fun `a dead device is replaced, and told unless the rule is to go on`() = runTest {
        for (action in listOf(InterruptionAction.CONTINUE, InterruptionAction.PAUSE, InterruptionAction.STOP)) {
            sink.events.clear()
            host.captures.clear()
            usbMicrophones()
            val engine = engine()
            engine.opened(
                ruled(InterruptionRules(inputLost = action), InputSelection.Device(AudioDeviceId("usb"))),
            )
            engine.start()
            host.captures.single().deliver(0.5f)

            host.captures.single().die(DesktopAudioError.DEVICE_LOST)

            val told: Int = sink.kinds().count { it == EngineEvent.DeviceLost }
            assertEquals(if (action == InterruptionAction.CONTINUE) 0 else 1, told, "$action")
            assertEquals(if (action == InterruptionAction.STOP) 1 else 2, host.captures.size, "$action")
            engine.close()
        }
    }

    @Test
    fun `without another device a pausing rule waits for the app and resume opens anew`() = runTest {
        for (behaviour in PauseBehavior.entries) {
            sink.events.clear()
            host.captures.clear()
            host.openFailure = null
            val engine = engine()
            engine.opened(ruled(InterruptionRules(inputLost = InterruptionAction.PAUSE), pause = behaviour))
            engine.start()
            host.captures.single().deliver(0.5f)
            host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND

            host.captures.single().die(DesktopAudioError.DEVICE_LOST)
            engine.pause()

            assertEquals(1, sink.kinds().count { it == EngineEvent.DeviceLost }, "$behaviour")
            assertFalse(sink.kinds().any { it is EngineEvent.Died }, "$behaviour ${sink.kinds()}")
            assertEquals(EngineEvent.InputGone(null), sink.kinds().last(), "$behaviour")
            assertIs<EngineCallResult.Failure>(engine.resume(), "$behaviour")

            host.openFailure = null
            assertEquals(EngineCallResult.Success, engine.resume(), "$behaviour")
            assertTrue(host.captures.last().running, "$behaviour")
            engine.close()
        }
    }

    @Test
    fun `without another device a rule that goes on has no input left`() = runTest {
        val engine = engine()
        engine.opened(ruled(InterruptionRules()))
        engine.start()
        host.captures.single().deliver(0.5f)
        host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertEquals(EngineEvent.Died(null), sink.kinds().last())
    }

    @Test
    fun `a wanted device that opens at the next device change is waited for`() = runTest {
        usbMicrophones()
        host.openFailure = DesktopAudioError.FAILED
        val engine = engine()
        val request = ruled(
            InterruptionRules(),
            InputSelection.Device(AudioDeviceId("usb")),
            start = InputStart.WaitOrFail(10.seconds),
        )
        val opening = async { engine.open(EngineOpenSpec(request, 1), sink) }
        runCurrent()
        assertFalse(opening.isCompleted)

        host.openFailure = null
        host.devices.value = listOf(
            DesktopDevice("usb", "USB mic", isInput = true, isOutput = false),
            DesktopDevice("other", "Other", isInput = true, isOutput = false),
        )
        runCurrent()

        assertIs<EngineOpenResult.Opened>(opening.await())
        assertEquals("usb", host.captures.last().request.deviceId)
        assertEquals(0, currentTime)
        engine.close()
    }
    @Test
    fun `a bluetooth headset that may fall back is moved to when it arrives`() = runTest {
        for (start in listOf(InputStart.Immediate, InputStart.WaitOrFallBack())) {
            val host = native(builtin)
            val engine = engine(host)
            engine.opened(ruled(InterruptionRules(), InputSelection.BluetoothHeadset(), start = start))
            engine.start()
            assertEquals("builtin", host.recording(), "$start")

            host.devices.value = listOf(builtin, buds)

            assertEquals("bt", host.recording(), "$start")
            engine.close()
        }
    }

    @Test
    fun `a chosen device that stays gone is not asked for by a resume`() = runTest {
        usbMicrophones()
        val engine = engine()
        engine.opened(
            ruled(InterruptionRules(inputLost = InterruptionAction.PAUSE), InputSelection.Device(AudioDeviceId("usb"))),
        )
        engine.start()
        host.captures.single().deliver(0.5f)
        host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND
        host.captures.single().die(DesktopAudioError.DEVICE_LOST)
        engine.pause()

        host.openFailure = null
        host.openFailureFor = { id -> DesktopAudioError.DEVICE_NOT_FOUND.takeIf { id == "usb" } }

        assertEquals(EngineCallResult.Success, engine.resume())
        assertNull(host.captures.last().request.deviceId)
        assertTrue(host.captures.last().running)
        engine.close()
    }

    @Test
    fun `a strict wait for a headset that leaves does not end on the built-in microphone`() = runTest {
        val host = native(builtin, jack)
        host.openFailureFor = { id -> DesktopAudioError.BUSY.takeIf { id == "jack" } }
        val engine = engine(host)
        val request = ruled(InterruptionRules(), InputSelection.ConnectedHeadset(), start = InputStart.WaitOrFail())
        val opening = async { engine.open(EngineOpenSpec(request, 1), sink) }
        runCurrent()
        assertFalse(opening.isCompleted)

        host.devices.value = listOf(builtin)
        runCurrent()

        val refused = assertIs<EngineOpenResult.Refused>(opening.await())
        assertIs<RecorderError.InputUnavailable>(refused.error)
        assertEquals(0, currentTime)
        assertTrue(host.captures.all { it.closed })
    }

    @Test
    fun `nothing is waited for where the selection names no device or the refusal will not pass`() = runTest {
        usbMicrophones()
        val cases: List<Pair<InputSelection, DesktopAudioError>> = listOf(
            InputSelection.SystemDefault to DesktopAudioError.BUSY,
            InputSelection.SystemDefault to DesktopAudioError.PERMISSION_DENIED,
            InputSelection.Device(AudioDeviceId("usb")) to DesktopAudioError.PERMISSION_DENIED,
        )
        for ((selection, failure) in cases) {
            host.openFailure = failure
            val request = ruled(InterruptionRules(), selection, start = InputStart.WaitOrFail(30.seconds))

            assertIs<EngineOpenResult.Refused>(engine().open(EngineOpenSpec(request, 1), sink), "$selection $failure")
            assertEquals(0, currentTime, "$selection $failure")
        }
    }

    @Test
    fun `a kept input that dies during a pause under a stopping rule is told`() = runTest {
        usbMicrophones()
        val engine = engine()
        engine.opened(ruled(InterruptionRules(inputLost = InterruptionAction.STOP), pause = PauseBehavior.KEEP_INPUT))
        engine.start()
        host.captures.single().deliver(0.5f)
        engine.pause()

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertEquals(1, sink.kinds().count { it == EngineEvent.DeviceLost })
        engine.close()
    }

    private fun pausingOnLoss(pause: PauseBehavior) =
        ruled(InterruptionRules(inputLost = InterruptionAction.PAUSE), pause = pause)

    @Test
    fun `a replacement that opens and will not start is not left for a resume`() = runTest {
        val engine = engine()
        engine.opened(pausingOnLoss(PauseBehavior.KEEP_INPUT))
        engine.start()
        host.captures.single().deliver(0.5f)
        host.startFailureFor = { DesktopAudioError.BUSY }

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)
        engine.pause()

        assertTrue(host.captures.all { it.closed })
        assertEquals(EngineEvent.InputGone(null), sink.kinds().last())
        host.startFailureFor = { null }
        assertEquals(EngineCallResult.Success, engine.resume())
        assertTrue(host.captures.last().running)
        engine.close()
    }

    @Test
    fun `an input is not told gone once a resume has opened another`() = runTest {
        val engine = engine()
        engine.opened(pausingOnLoss(PauseBehavior.RELEASE_INPUT))
        engine.start()
        host.captures.single().deliver(0.5f)
        // While the replacement is being opened, the app's pause and resume open one of their own.
        host.onOpenCapture = {
            host.onOpenCapture = {}
            engine.pause()
            engine.resume()
            host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND
        }

        host.captures.single().die(DesktopAudioError.DEVICE_LOST)

        assertFalse(sink.kinds().any { it is EngineEvent.InputGone }, "${sink.kinds()}")
        assertTrue(host.captures.last().running)
        engine.close()
    }

    @Test
    fun `a headset that will not open gives way to the next listed one`() = runTest {
        for (start in listOf(InputStart.WaitOrFail(), InputStart.WaitOrFallBack(), InputStart.Immediate)) {
            val host = native(builtin, usbMic, buds)
            host.openFailureFor = { id -> DesktopAudioError.BUSY.takeIf { id == "usb" } }
            val engine = engine(host)

            engine.opened(ruled(InterruptionRules(), InputSelection.ConnectedHeadset(), start = start))

            assertEquals("bt", host.recording(), "$start")
            assertEquals(0, currentTime, "$start")
            engine.close()
        }
    }

}

