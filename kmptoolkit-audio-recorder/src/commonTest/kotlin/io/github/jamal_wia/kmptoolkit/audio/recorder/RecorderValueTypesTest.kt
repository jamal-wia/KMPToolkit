package io.github.jamal_wia.kmptoolkit.audio.recorder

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
        RecordingOutputs(processors = listOf(AudioProcessor { }))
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
        rejected { SplitPolicy(maxBytes = 0) }
        SplitPolicy(maxBytes = 1)
        rejected { StartTrigger.OnSound(thresholdDbfs = 0.1f) }
        rejected { StartTrigger.OnSound(thresholdDbfs = Float.NaN) }
        rejected { StartTrigger.OnSound(hold = (-1).milliseconds) }
        rejected { Monitoring(gain = -0.1f) }
        rejected { Monitoring(gain = Float.POSITIVE_INFINITY) }
        rejected { LevelSettings(window = Duration.ZERO) }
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
    fun requestEqualityCoversEveryField() {
        fun request(
            out: RecordingOutputs = outputs,
            sources: AudioSources = AudioSources.microphone(),
            format: CaptureFormat = CaptureFormat(),
            processing: ProcessingRequest = ProcessingRequest.Off,
            recordingId: RecordingId = id,
            interruption: InterruptionPolicy = InterruptionPolicy.Stop,
            deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FollowSystem,
            pause: PauseBehavior = PauseBehavior.ReleaseInput,
            preRoll: Duration = Duration.ZERO,
            trigger: StartTrigger = StartTrigger.Immediate,
            split: SplitPolicy? = null,
            monitoring: Monitoring? = null,
            level: LevelSettings = LevelSettings(),
            storage: RecordingStorage = RecordingStorage(),
            free: Long = 1,
        ): RecordingRequest = RecordingRequest(
            out, sources, format, processing, recordingId, interruption, deviceLoss, pause, preRoll, trigger, split,
            monitoring, level, storage, free,
        )
        assertValue(
            { request() },
            request(out = RecordingOutputs(stream = StreamOutput(1))),
            request(sources = AudioSources.microphone(InputSelection.BuiltIn)),
            request(format = CaptureFormat(sampleRate = 16_000)),
            request(processing = ProcessingRequest.VoiceCommunication),
            request(recordingId = RecordingId("b")),
            request(interruption = InterruptionPolicy.Continue),
            request(deviceLoss = DeviceLossPolicy.Stop),
            request(pause = PauseBehavior.KeepInput),
            request(preRoll = 1.seconds),
            request(trigger = StartTrigger.OnSound()),
            request(split = SplitPolicy(maxBytes = 1)),
            request(monitoring = Monitoring()),
            request(level = LevelSettings(window = 1.seconds)),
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
        fun chunk(): AudioChunk = AudioChunk(id, 0, samples, 2, 10, 0, null)
        assertNotEquals(chunk(), chunk())
        assertEquals(2, chunk().frameCount)
        assertContentEquals(samples, chunk().samples)
        assertEquals(
            "AudioChunk(recordingId=RecordingId(value=a), track=0, frameCount=2, channelCount=2, startFrame=10, " +
                "droppedFrames=0, captureTimeNanos=null)",
            chunk().toString(),
        )
        rejected { AudioChunk(id, 0, FloatArray(3), 2, 0, 0, null) }
        rejected { AudioChunk(id, 0, samples, 0, 0, 0, null) }
        rejected { AudioChunk(id, -1, samples, 1, 0, 0, null) }
        rejected { AudioChunk(id, 0, samples, 1, -1, 0, null) }
        rejected { AudioChunk(id, 0, samples, 1, 0, -1, null) }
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
            { RecordingEvent.AudioLost(id, 1, 0, 2, LossCause.PlatformOverrun) },
            RecordingEvent.AudioLost(RecordingId("b"), 1, 0, 2, LossCause.PlatformOverrun),
            RecordingEvent.AudioLost(id, 2, 0, 2, LossCause.PlatformOverrun),
            RecordingEvent.AudioLost(id, 1, 1, 2, LossCause.PlatformOverrun),
            RecordingEvent.AudioLost(id, 1, 0, 3, LossCause.PlatformOverrun),
            RecordingEvent.AudioLost(id, 1, 0, 2, LossCause.IngestOverflow),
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
}
