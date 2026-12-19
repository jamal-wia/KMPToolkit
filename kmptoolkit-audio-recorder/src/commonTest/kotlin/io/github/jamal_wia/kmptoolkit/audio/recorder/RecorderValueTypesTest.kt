package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.files.Durability
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The bounds and equality of the public value types of a recording. */
class RecorderValueTypesTest {

    private val outputs: RecordingOutputs = RecordingOutputs(stream = StreamOutput())
    private val id: RecordingId = RecordingId("a")

    private fun rejected(block: () -> Unit) {
        assertFailsWith<IllegalArgumentException> { block() }
    }

    /** [variants] each differ from [base] in one field; [base] equals a second build of itself. */
    private fun <T : Any> assertValue(base: () -> T, vararg variants: T) {
        assertEquals(base(), base())
        assertEquals(base().hashCode(), base().hashCode())
        assertEquals(base().toString(), base().toString())
        for (variant: T in variants) {
            assertNotEquals(base(), variant)
            assertNotEquals(base().toString(), variant.toString())
        }
    }

    @Test
    fun captureFormatBounds() {
        rejected { CaptureFormat(sampleRate = 7_999) }
        CaptureFormat(sampleRate = 8_000)
        CaptureFormat(sampleRate = 192_000)
        rejected { CaptureFormat(sampleRate = 192_001) }
        rejected { CaptureFormat(channelCount = 0) }
        CaptureFormat(channelCount = 1)
        CaptureFormat(channelCount = 8)
        rejected { CaptureFormat(channelCount = 9) }
        rejected { CaptureFormat(chunkDuration = Duration.ZERO) }
        rejected { CaptureFormat(chunkDuration = 999.microseconds) }
        CaptureFormat(chunkDuration = 1.milliseconds)
        CaptureFormat(chunkDuration = 1.seconds)
        rejected { CaptureFormat(chunkDuration = 1001.milliseconds) }
    }

    @Test
    fun requestBounds() {
        rejected { RecordingRequest(outputs, preRoll = (-1).milliseconds) }
        RecordingRequest(outputs, preRoll = 60.seconds)
        rejected { RecordingRequest(outputs, preRoll = 60_001.milliseconds) }
        rejected { RecordingRequest(outputs, minimumFreeSpaceBytes = -1) }
        RecordingRequest(outputs, minimumFreeSpaceBytes = 0)
        rejected { RecordingId("") }
        rejected { RecordingId(" ") }
        RecordingId("x".repeat(128))
        rejected { RecordingId("x".repeat(129)) }
        assertNotEquals(RecordingRequest(outputs).id, RecordingRequest(outputs).id)
    }

    @Test
    fun outputBounds() {
        rejected { RecordingOutputs() }
        rejected { RecordingOutputs(files = listOf(WavOutput(), WavOutput())) }
        RecordingOutputs(files = listOf(WavOutput(), WavOutput(OutputId("second"))))
        RecordingOutputs(processors = listOf(ProcessorOutput(OutputId("p"), AudioProcessor { })))
        rejected {
            RecordingOutputs(
                processors = listOf(
                    ProcessorOutput(OutputId("p"), AudioProcessor { }),
                    ProcessorOutput(OutputId("p"), AudioProcessor { }),
                ),
            )
        }
        rejected {
            RecordingOutputs(
                files = listOf(WavOutput(OutputId("p"))),
                processors = listOf(ProcessorOutput(OutputId("p"), AudioProcessor { })),
            )
        }
        rejected { StreamOutput(0) }
        StreamOutput(1)
        rejected { OutputId("") }
        rejected { WavOutput(path = " ") }
        rejected { WavOutput(backlog = Duration.ZERO) }
        rejected { EncodedOutput(OutputId("e"), Codec.Flac(), path = "") }
        rejected { EncodedOutput(OutputId("e"), Codec.Flac(), backlog = Duration.ZERO) }
    }

    @Test
    fun codecBounds() {
        rejected { Codec.Aac(15_999) }
        Codec.Aac(16_000)
        Codec.Aac(320_000)
        rejected { Codec.Aac(320_001) }
        rejected { Codec.Opus(bitRate = 5_999) }
        Codec.Opus(bitRate = 6_000)
        Codec.Opus(bitRate = 510_000)
        rejected { Codec.Opus(bitRate = 510_001) }
        rejected { Codec.Opus(complexity = -1) }
        Codec.Opus(complexity = 0)
        Codec.Opus(complexity = 10)
        rejected { Codec.Opus(complexity = 11) }
        rejected { Codec.Flac(-1) }
        Codec.Flac(0)
        Codec.Flac(8)
        rejected { Codec.Flac(9) }
    }

    @Test
    fun policyAndSourceBounds() {
        rejected { SplitPolicy() }
        rejected { SplitPolicy(maxDuration = Duration.ZERO) }
        rejected { SplitPolicy(maxBytes = 65_535) }
        SplitPolicy(maxBytes = 65_536)
        rejected { SplitPolicy(maxDuration = 999.milliseconds) }
        SplitPolicy(maxDuration = 1.seconds)
        rejected { StartTrigger.OnSound(thresholdDbfs = 0.1f) }
        rejected { StartTrigger.OnSound(thresholdDbfs = Float.NaN) }
        rejected { StartTrigger.OnSound(hold = (-1).milliseconds) }
        rejected { Monitoring(gain = -0.1f) }
        rejected { Monitoring(gain = Float.POSITIVE_INFINITY) }
        rejected { LevelSettings(window = 999.microseconds) }
        LevelSettings(window = 1.milliseconds)
        LevelSettings(window = 10.seconds)
        rejected { LevelSettings(window = 10_001.milliseconds) }
        rejected { LevelSettings(floorDbfs = 0f) }
        rejected { LevelSettings(silenceThresholdDbfs = 1f) }
        rejected { LevelSettings(silenceHold = (-1).milliseconds) }
        rejected { TrackLayout.Mixed(microphoneGain = -0.1f) }
        rejected { TrackLayout.Mixed(deviceGain = 4.1f) }
        TrackLayout.Mixed(0f, 4f)
        rejected { DeviceAudioScope.Process(0) }
        val microphone: AudioSources = AudioSources.microphone()
        val device: AudioSources = AudioSources.deviceAudio(DeviceAudioScope.System)
        val both: AudioSources = AudioSources.combined(microphone, device, TrackLayout.Separate)
        rejected { AudioSources.combined(device, device, TrackLayout.Separate) }
        rejected { AudioSources.combined(microphone, microphone, TrackLayout.Separate) }
        rejected { AudioSources.combined(microphone, both, TrackLayout.Separate) }
    }

    @Test
    fun pcmFormatBounds() {
        rejected { PcmFormat(0, 1, SampleFormat.INT16) }
        rejected { PcmFormat(768_001, 1, SampleFormat.INT16) }
        rejected { PcmFormat(16_000, 0, SampleFormat.INT16) }
        rejected { PcmFormat(16_000, 9, SampleFormat.INT16) }
        assertValue(
            { PcmFormat(16_000, 1, SampleFormat.INT16) },
            PcmFormat(8_000, 1, SampleFormat.INT16),
            PcmFormat(16_000, 2, SampleFormat.INT16),
            PcmFormat(16_000, 1, SampleFormat.INT24),
        )
    }

    @Test
    fun aNegativeSilenceGraceIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            RecordingRequest(outputs = outputs, silencedGrace = (-1).milliseconds)
        }
    }

    @Test
    fun requestEqualityCoversEveryField() {
        fun request(
            out: RecordingOutputs = outputs,
            sources: AudioSources = AudioSources.microphone(),
            format: CaptureFormat = CaptureFormat(),
            processing: ProcessingRequest = ProcessingRequest.Off,
            recordingId: RecordingId = id,
            interruption: InterruptionPolicy = InterruptionPolicy.STOP,
            deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FOLLOW_SYSTEM,
            pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
            preRoll: Duration = Duration.ZERO,
            trigger: StartTrigger = StartTrigger.Immediate,
            split: SplitPolicy? = null,
            monitoring: Monitoring? = null,
            level: LevelSettings = LevelSettings(),
            storage: RecordingStorage = RecordingStorage(),
            free: Long = 1,
            signal: InputSignal = InputSignal.AUTO,
            grace: Duration = 400.milliseconds,
        ): RecordingRequest = RecordingRequest(
            out, sources, format, processing, recordingId, interruption, deviceLoss, pause, preRoll, trigger, split,
            monitoring, level, storage, free, inputSignal = signal, silencedGrace = grace,
        )
        assertValue(
            { request() },
            request(out = RecordingOutputs(stream = StreamOutput(1))),
            request(sources = AudioSources.microphone(InputSelection.BuiltIn)),
            request(format = CaptureFormat(sampleRate = 16_000)),
            request(processing = ProcessingRequest.VoiceCommunication),
            request(recordingId = RecordingId("b")),
            request(interruption = InterruptionPolicy.CONTINUE),
            request(deviceLoss = DeviceLossPolicy.STOP),
            request(pause = PauseBehavior.KEEP_INPUT),
            request(preRoll = 1.seconds),
            request(trigger = StartTrigger.OnSound()),
            request(split = SplitPolicy(maxBytes = 65_536)),
            request(monitoring = Monitoring()),
            request(grace = 1.seconds),
            request(level = LevelSettings(window = 1.seconds)),
            request(signal = InputSignal.RAW),
            request(signal = InputSignal.SPEECH),
            request(storage = RecordingStorage(fileNamePrefix = "other")),
            request(free = 2),
        )
    }

    @Test
    fun outputEquality() {
        assertValue(
            { WavOutput(OutputId("w"), "/a", Durability.Buffered, 1.seconds) },
            WavOutput(OutputId("x"), "/a", Durability.Buffered, 1.seconds),
            WavOutput(OutputId("w"), "/b", Durability.Buffered, 1.seconds),
            WavOutput(OutputId("w"), "/a", Durability.Synced, 1.seconds),
            WavOutput(OutputId("w"), "/a", Durability.Buffered, 2.seconds),
        )
        assertValue(
            { EncodedOutput(OutputId("e"), Codec.Flac(), "/a", 1.seconds) },
            EncodedOutput(OutputId("f"), Codec.Flac(), "/a", 1.seconds),
            EncodedOutput(OutputId("e"), Codec.Flac(1), "/a", 1.seconds),
            EncodedOutput(OutputId("e"), Codec.Flac(), "/b", 1.seconds),
            EncodedOutput(OutputId("e"), Codec.Flac(), "/a", 2.seconds),
        )
        assertValue<Codec>(
            { Codec.Opus() },
            Codec.Opus(bitRate = 6_000),
            Codec.Opus(application = OpusApplication.VOIP),
            Codec.Opus(complexity = 0),
            Codec.Aac(),
        )
    }

    @Test
    fun chunkIsAnIdentityWithoutContentsInItsText() {
        val samples: FloatArray = floatArrayOf(0.125f, -0.125f, 0.5f, -0.5f)
        fun chunk(): AudioChunk = AudioChunk(id, 0, samples, 2, 16_000, 10, 0, null)
        assertNotEquals(chunk(), chunk())
        assertEquals(2, chunk().frameCount)
        assertContentEquals(samples, chunk().samples)
        assertEquals(
            "AudioChunk(recordingId=RecordingId(value=a), track=0, frameCount=2, channelCount=2, sampleRate=16000, " +
                "startFrame=10, " +
                "droppedFrames=0, captureTimeNanos=null)",
            chunk().toString(),
        )
        rejected { AudioChunk(id, 0, FloatArray(3), 2, 16_000, 0, 0, null) }
        rejected { AudioChunk(id, 0, samples, 0, 16_000, 0, 0, null) }
        rejected { AudioChunk(id, -1, samples, 1, 16_000, 0, 0, null) }
        rejected { AudioChunk(id, 0, samples, 1, 16_000, -1, 0, null) }
        rejected { AudioChunk(id, 0, samples, 1, 16_000, 0, -1, null) }
        rejected { AudioChunk(id, 0, samples, 1, 0, 0, 0, null) }
    }

    @Test
    fun readBackAndResultEquality() {
        val format = CaptureFormat()
        assertValue(
            { ActualFormat(format, 48_000, 1, CapturePrecision.FLOAT32, null) },
            ActualFormat(format, null, 1, CapturePrecision.FLOAT32, null),
            ActualFormat(format, 48_000, 2, CapturePrecision.FLOAT32, null),
            ActualFormat(format, 48_000, 1, CapturePrecision.INT16, null),
            ActualFormat(format, 48_000, 1, CapturePrecision.FLOAT32, 44_100),
        )
        assertValue(
            { RecordingEvent.AudioLost(id, 1, 0, 2, LossCause.PLATFORM_OVERRUN) },
            RecordingEvent.AudioLost(RecordingId("b"), 1, 0, 2, LossCause.PLATFORM_OVERRUN),
            RecordingEvent.AudioLost(id, 2, 0, 2, LossCause.PLATFORM_OVERRUN),
            RecordingEvent.AudioLost(id, 1, 1, 2, LossCause.PLATFORM_OVERRUN),
            RecordingEvent.AudioLost(id, 1, 0, 3, LossCause.PLATFORM_OVERRUN),
            RecordingEvent.AudioLost(id, 1, 0, 2, LossCause.INGEST_OVERFLOW),
        )
        assertValue(
            { PlannedFile(OutputId("w"), "/a", 0) },
            PlannedFile(OutputId("x"), "/a", 0),
            PlannedFile(OutputId("w"), "/b", 0),
            PlannedFile(OutputId("w"), "/a", 1),
        )
        assertValue(
            { Unsupported(UnsupportedCode.PLATFORM_CANNOT, "1") },
            Unsupported(UnsupportedCode.HARDWARE_ABSENT, "1"),
            Unsupported(UnsupportedCode.PLATFORM_CANNOT),
        )
        assertValue(
            { LevelReading(1, -1f, -2f, 0.5f) },
            LevelReading(2, -1f, -2f, 0.5f),
            LevelReading(1, -3f, -2f, 0.5f),
            LevelReading(1, -1f, -3f, 0.5f),
            LevelReading(1, -1f, -2f, 0.25f),
        )
    }

    @Test
    fun sourcesAreReadable() {
        val microphone: AudioSources = AudioSources.microphone(InputSelection.BuiltIn)
        val device: AudioSources = AudioSources.deviceAudio(DeviceAudioScope.ThisApp)
        val both: AudioSources = AudioSources.combined(microphone, device, TrackLayout.Separate)
        fun read(sources: AudioSources): List<Any?> =
            listOf(sources.microphoneInput, sources.deviceAudioScope, sources.layout)
        assertEquals(listOf<Any?>(InputSelection.BuiltIn, null, null), read(microphone))
        assertEquals(listOf<Any?>(null, DeviceAudioScope.ThisApp, null), read(device))
        assertEquals(
            listOf<Any?>(InputSelection.BuiltIn, DeviceAudioScope.ThisApp, TrackLayout.Separate),
            read(both),
        )
    }

    @Test
    fun settingsEquality() {
        assertValue(
            { ProcessingRequest(Toggle.OFF, Toggle.OFF, Toggle.OFF, Toggle.OFF) },
            ProcessingRequest(noiseSuppression = Toggle.ON),
            ProcessingRequest(echoCancellation = Toggle.ON),
            ProcessingRequest(gainControl = Toggle.ON),
            ProcessingRequest(voiceIsolation = Toggle.ON),
        )
        assertValue<TrackLayout>(
            { TrackLayout.Mixed(1f, 1f) },
            TrackLayout.Mixed(2f, 1f),
            TrackLayout.Mixed(1f, 2f),
        )
        assertValue<DeviceAudioScope>(
            { DeviceAudioScope.Process(1, true) },
            DeviceAudioScope.Process(2, true),
            DeviceAudioScope.Process(1, false),
        )
        assertValue(
            { LevelSettings(1.seconds, -40f, -40f, 1.seconds) },
            LevelSettings(2.seconds, -40f, -40f, 1.seconds),
            LevelSettings(1.seconds, -30f, -40f, 1.seconds),
            LevelSettings(1.seconds, -40f, -30f, 1.seconds),
            LevelSettings(1.seconds, -40f, -40f, 2.seconds),
        )
        assertValue(
            { SplitPolicy(1.seconds, 65_536) },
            SplitPolicy(2.seconds, 65_536),
            SplitPolicy(1.seconds, 65_537),
        )
        assertValue(
            { Monitoring(1f, true) },
            Monitoring(0.5f, true),
            Monitoring(1f, false),
        )
        assertValue<StartTrigger>(
            { StartTrigger.OnSound(-40f, 1.seconds) },
            StartTrigger.OnSound(-30f, 1.seconds),
            StartTrigger.OnSound(-40f, 2.seconds),
        )
        val processor = AudioProcessor { }
        assertValue(
            { ProcessorOutput(OutputId("p"), processor) },
            ProcessorOutput(OutputId("q"), processor),
        )
        assertNotEquals(
            ProcessorOutput(OutputId("p"), processor),
            ProcessorOutput(OutputId("p"), AudioProcessor { }),
        )
    }

    private val format: CaptureFormat = CaptureFormat()
    private val actual: ActualFormat = ActualFormat(format, 48_000, 1, CapturePrecision.FLOAT32, null)
    private val applied: AppliedProcessing = applied()
    private val input: ActualInput = ActualInput(null, InputKind.BUILT_IN, 48_000)

    private fun applied(
        noise: Applied = Applied.OFF,
        echo: Applied = Applied.OFF,
        gain: Applied = Applied.OFF,
        isolation: Applied = Applied.OFF,
        mode: SystemMicrophoneMode? = null,
    ): AppliedProcessing = AppliedProcessing(noise, echo, gain, isolation, mode)

    @Test
    fun deviceAndReadBackEquality() {
        fun device(
            id: String = "1",
            kind: InputKind = InputKind.USB,
            name: String? = "n",
            isInput: Boolean = true,
            isOutput: Boolean = false,
            rates: List<Int> = listOf(48_000),
            channels: Int? = 1,
        ): AudioDeviceInfo = AudioDeviceInfo(AudioDeviceId(id), kind, name, isInput, isOutput, rates, channels)
        assertValue(
            { device() },
            device(id = "2"),
            device(kind = InputKind.OTHER),
            device(name = null),
            device(isInput = false),
            device(isOutput = true),
            device(rates = listOf(16_000)),
            device(channels = 2),
        )
        assertValue(
            { ActualInput(device(), InputKind.USB, 48_000) },
            ActualInput(null, InputKind.USB, 48_000),
            ActualInput(device(), InputKind.OTHER, 48_000),
            ActualInput(device(), InputKind.USB, 16_000),
            ActualInput(device(), InputKind.USB, 48_000, ActualSignal.RAW),
        )
        assertValue(
            { applied() },
            applied(noise = Applied.ON),
            applied(echo = Applied.ON),
            applied(gain = Applied.ON),
            applied(isolation = Applied.ON),
            applied(mode = SystemMicrophoneMode.STANDARD),
        )
        fun report(
            formatAnswer: Support = Support.Supported,
            sources: Support = Support.Supported,
            processing: Map<ProcessingFeature, Support> = emptyMap(),
            codecs: Map<OutputId, Support> = emptyMap(),
            inputAnswer: Support = Support.Supported,
            monitoring: Support = Support.Supported,
            pause: Support = Support.Supported,
            silence: Support = Support.Supported,
            timestamps: Support = Support.Supported,
            signals: Map<InputSignal, Support>? = null,
        ): SupportReport = if (signals == null) {
            SupportReport(
                formatAnswer, sources, processing, codecs, inputAnswer, monitoring, pause, silence, timestamps,
            )
        } else {
            SupportReport(
                formatAnswer, sources, processing, codecs, inputAnswer, monitoring, pause, silence, timestamps,
                inputSignals = signals,
            )
        }
        val no: Support = Support.Unknown
        assertValue(
            { report() },
            report(formatAnswer = no),
            report(sources = no),
            report(processing = mapOf(ProcessingFeature.GAIN_CONTROL to no)),
            report(codecs = mapOf(OutputId("e") to no)),
            report(inputAnswer = no),
            report(monitoring = no),
            report(pause = no),
            report(silence = no),
            report(timestamps = no),
            report(signals = mapOf(InputSignal.RAW to Support.Supported)),
        )
    }

    @Test
    fun preparedAndResultEquality() {
        fun prepared(
            recordingId: RecordingId = id,
            captured: ActualFormat = actual,
            actualInput: ActualInput? = input,
            processing: AppliedProcessing = applied,
            files: List<PlannedFile> = emptyList(),
        ): PreparedRecording = PreparedRecording(recordingId, captured, actualInput, processing, files)
        val otherFormat = ActualFormat(format, 1, 1, CapturePrecision.FLOAT32, null)
        assertValue(
            { prepared() },
            prepared(recordingId = RecordingId("b")),
            prepared(captured = otherFormat),
            prepared(actualInput = null),
            prepared(processing = applied(noise = Applied.ON)),
            prepared(files = listOf(PlannedFile(OutputId("w"), "/a", 0))),
        )
        fun result(
            recordingId: RecordingId = id,
            frames: Long = 1,
            duration: Duration = 1.seconds,
            captured: ActualFormat = actual,
            files: List<RecordedFile> = emptyList(),
            lost: Long = 0,
        ): RecordingResult = RecordingResult(recordingId, frames, duration, captured, files, lost)
        assertValue(
            { result() },
            result(recordingId = RecordingId("b")),
            result(frames = 2),
            result(duration = 2.seconds),
            result(captured = otherFormat),
            result(files = listOf(RecordedFile(OutputId("w"), "/a", 1, 0, 0, 16_000, true, null))),
            result(lost = 1),
        )
    }

    /** Every event, checked against a copy with each of its fields changed in turn. */
    @Test
    fun eventEquality() {
        val b = RecordingId("b")
        val out = OutputId("w")
        val other = OutputId("x")
        val otherFormat = ActualFormat(format, 1, 1, CapturePrecision.FLOAT32, null)
        val otherInput = ActualInput(null, InputKind.USB, 48_000)
        assertValue<RecordingEvent>(
            { RecordingEvent.InputStarted(id, 1, input, actual) },
            RecordingEvent.InputStarted(b, 1, input, actual),
            RecordingEvent.InputStarted(id, 2, input, actual),
            RecordingEvent.InputStarted(id, 1, null, actual),
            RecordingEvent.InputStarted(id, 1, input, otherFormat),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.InputChanged(id, 1, input) },
            RecordingEvent.InputChanged(b, 1, input),
            RecordingEvent.InputChanged(id, 2, input),
            RecordingEvent.InputChanged(id, 1, otherInput),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.InputSilenced(id, 1, true) },
            RecordingEvent.InputSilenced(b, 1, true),
            RecordingEvent.InputSilenced(id, 2, true),
            RecordingEvent.InputSilenced(id, 1, false),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.Interrupted(id, 1, InterruptionReason.InputDeviceLost) },
            RecordingEvent.Interrupted(b, 1, InterruptionReason.InputDeviceLost),
            RecordingEvent.Interrupted(id, 2, InterruptionReason.InputDeviceLost),
            RecordingEvent.Interrupted(id, 1, InterruptionReason.ProjectionStopped),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.InterruptionEnded(id, 1, true) },
            RecordingEvent.InterruptionEnded(b, 1, true),
            RecordingEvent.InterruptionEnded(id, 2, true),
            RecordingEvent.InterruptionEnded(id, 1, false),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.ProcessingChanged(id, 1, applied) },
            RecordingEvent.ProcessingChanged(b, 1, applied),
            RecordingEvent.ProcessingChanged(id, 2, applied),
            RecordingEvent.ProcessingChanged(id, 1, applied(noise = Applied.ON)),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.SilenceChanged(id, 1, true) },
            RecordingEvent.SilenceChanged(b, 1, true),
            RecordingEvent.SilenceChanged(id, 2, true),
            RecordingEvent.SilenceChanged(id, 1, false),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.ExtensionFileFailed(id, 1) },
            RecordingEvent.ExtensionFileFailed(b, 1),
            RecordingEvent.ExtensionFileFailed(id, 2),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.TriggerFired(id, 1) },
            RecordingEvent.TriggerFired(b, 1),
            RecordingEvent.TriggerFired(id, 2),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.OutputFailed(id, 1, out, OutputError.StorageLow) },
            RecordingEvent.OutputFailed(b, 1, out, OutputError.StorageLow),
            RecordingEvent.OutputFailed(id, 2, out, OutputError.StorageLow),
            RecordingEvent.OutputFailed(id, 1, other, OutputError.StorageLow),
            RecordingEvent.OutputFailed(id, 1, out, OutputError.Backlog(1)),
        )
        val file = RecordedFile(OutputId("w"), "/a", 1, 0, 0, 16_000, true, null)
        assertValue<RecordingEvent>(
            { RecordingEvent.PartCompleted(id, 1, out, file) },
            RecordingEvent.PartCompleted(b, 1, out, file),
            RecordingEvent.PartCompleted(id, 2, out, file),
            RecordingEvent.PartCompleted(id, 1, other, file),
            RecordingEvent.PartCompleted(id, 1, out, RecordedFile(OutputId("w"), "/b", 1, 0, 0, 16_000, true, null)),
        )
        assertValue<RecordingEvent>(
            { RecordingEvent.EventsLost(id, 1, 2) },
            RecordingEvent.EventsLost(b, 1, 2),
            RecordingEvent.EventsLost(id, 2, 2),
            RecordingEvent.EventsLost(id, 1, 3),
        )
    }
}

