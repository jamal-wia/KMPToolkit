@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.RECORDINGS
import io.github.jamal_wia.kmptoolkit.audio.recorder.AnyEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.DefaultAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.EpochClock
import io.github.jamal_wia.kmptoolkit.audio.recorder.FakeMonitor
import io.github.jamal_wia.kmptoolkit.audio.recorder.FakeRecordingFileSystem
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileNameToken
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingFileSystem
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ScriptedEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.SplitPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.DefaultFileSinkFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkListener
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkOpening
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.request
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import io.github.jamal_wia.kmptoolkit.files.testing.FakeOperation
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

private val FORMAT = PcmFormat(16_000, 1, SampleFormat.INT16)

/** The recorder's view of the fake file system. */
private class FilesView(private val files: FakeFileAccess) : RecordingFileSystem by FakeRecordingFileSystem() {
    // The configured directory is a host path ([RECORDINGS]); the in-memory files are named by logical paths.
    override fun resolve(directory: String, name: String): String =
        // path-hygiene-ignore: PH4 logical names of the in-memory file system, never a host path
        (if (directory == RECORDINGS) "/recordings" else directory) + "/" + name

    override fun ensureWritableDirectory(path: String): Boolean = true
    override fun freeSpaceBytes(path: String): Long = Long.MAX_VALUE
    override fun exists(path: String): Boolean = files.metadata(path) != null
    override fun isRegularFile(path: String): Boolean = files.metadata(path) != null
    override fun delete(path: String) {
        files.delete(path)
    }
}

private class Reports : FileSinkListener {
    val failures: MutableList<OutputError> = mutableListOf()
    val parts: MutableList<RecordedFile> = mutableListOf()
    override fun onFailed(error: OutputError) {
        failures += error
    }

    override fun onPartCompleted(file: RecordedFile) {
        parts += file
    }
}

class FileSinksTest {
    private val files: FakeFileAccess = recordingsDirectory().also { it.createDirectory("/recordings") }
    private val reports = Reports()

    private suspend fun TestScope.open(
        output: FileOutput,
        split: SplitPolicy? = null,
        tracks: Int = 1,
        maxWavDataBytes: Long? = null,
    ): FileSink {
        val factory = DefaultFileSinkFactory(
            files,
            CommonEncoderPort(),
            FilesView(files),
            StandardTestDispatcher(testScheduler),
            maxWavDataBytes,
        )
        val spec = FileSinkSpec(output, FORMAT, tracks, split, "/rec", "r_1_t")
        return assertIs<FileSinkOpening.Opened>(factory.open(spec, reports)).sink
    }

    private fun ramp(from: Int, count: Int): FloatArray = FloatArray(count) { (from + it) / 32_768f }

    private fun samplesOf(path: String): List<Int> {
        val bytes: ByteArray = files.bytes(path)
        return (44 until bytes.size step 2).map {
            ((bytes[it].toInt() and 0xFF) or (bytes[it + 1].toInt() shl 8))
        }
    }

    @Test
    fun aDurationSplitCutsAtTheExactFrame() = runTest {
        val sink: FileSink = open(WavOutput(), SplitPolicy(maxDuration = 1.seconds))
        sink.write(0, ramp(0, 15_000))
        sink.write(0, ramp(15_000, 1_000))
        testScheduler.runCurrent()
        // Full, but nothing has to follow: the next part opens with the next audio.
        assertEquals(emptyList(), reports.parts.map { it.part })
        sink.write(0, ramp(16_000, 500))
        testScheduler.runCurrent()
        assertEquals(listOf(1), reports.parts.map { it.part })
        val result: List<RecordedFile> = sink.finish()
        assertEquals(
            listOf("/rec/r_1_t_wav_p01.wav", "/rec/r_1_t_wav_p02.wav"),
            result.map { it.path },
        )
        assertEquals(listOf(0L to 16_000L, 16_000L to 500L), result.map { it.startFrame to it.frames })
        assertTrue(result.all { it.complete })
        assertEquals((0 until 16_000).toList(), samplesOf(result[0].path))
        assertEquals((16_000 until 16_500).toList(), samplesOf(result[1].path))
        assertEquals(result.map { it.path }, sink.files.map { it.path })
    }

    @Test
    fun theWavLimitRollsOverAndExplicitPathsGetAPartSuffix() = runTest {
        val sink: FileSink = open(WavOutput(path = "/rec/take.one.wav"), maxWavDataBytes = 1_000)
        sink.write(0, ramp(0, 1_200))
        val result: List<RecordedFile> = sink.finish()
        assertEquals(
            listOf("/rec/take.one.wav", "/rec/take.one_p02.wav", "/rec/take.one_p03.wav"),
            result.map { it.path },
        )
        assertEquals(listOf(500L, 500L, 200L), result.map { it.frames })
        assertEquals((500 until 1_000).toList(), samplesOf(result[1].path))
    }

    @Test
    fun aByteLimitKeepsEveryWavPartWithinIt() = runTest {
        val sink: FileSink = open(WavOutput(), SplitPolicy(maxBytes = 65_536))
        sink.write(0, FloatArray(40_000))
        val result: List<RecordedFile> = sink.finish()
        assertEquals(listOf(32_746L, 7_254L), result.map { it.frames })
        assertEquals(65_536, files.bytes(result[0].path).size)
    }

    @Test
    fun silenceHoldsThePositionsAndTracksGetTheirOwnFiles() = runTest {
        val sink: FileSink = open(WavOutput(path = "/rec/take.wav"), tracks = 2)
        sink.write(0, ramp(1, 2))
        sink.writeSilence(0, 5_000)
        sink.write(0, ramp(3, 1))
        sink.write(1, ramp(7, 1))
        val result: List<RecordedFile> = sink.finish()
        assertEquals(listOf("/rec/take.wav", "/rec/take_t1.wav"), result.map { it.path })
        assertEquals(listOf(1, 2) + List(5_000) { 0 } + 3, samplesOf("/rec/take.wav"))
        assertEquals(listOf(7), samplesOf("/rec/take_t1.wav"))
    }

    @Test
    fun aBacklogEndsTheOutputButKeepsWhatWasQueued() = runTest {
        val sink: FileSink = open(WavOutput(backlog = 100.milliseconds))
        // The worker has not run yet: everything below waits in the queue.
        sink.write(0, ramp(0, 1_000))
        sink.write(0, ramp(1_000, 600))
        sink.write(0, ramp(1_600, 100))
        sink.write(0, ramp(1_700, 1))
        assertEquals(listOf<OutputError>(OutputError.Backlog(1_700)), reports.failures)
        val result: RecordedFile = sink.finish().single()
        assertEquals(1_600, result.frames)
        assertEquals(false, result.complete)
        assertEquals(OutputError.Backlog(1_700), result.error)
        assertEquals((0 until 1_600).toList(), samplesOf(result.path))
    }

    @Test
    fun aFullDiskEndsTheOutputWithWhatWasConfirmed() = runTest {
        val sink: FileSink = open(WavOutput())
        sink.write(0, ramp(0, 10))
        testScheduler.runCurrent()
        files.failNext(FakeOperation.Write, FileError.NoSpace("/rec/r_1_t_wav_p01.wav"))
        sink.write(0, ramp(10, 10))
        testScheduler.runCurrent()
        sink.write(0, ramp(20, 10))
        assertIs<FileError.NoSpace>(assertIs<OutputError.File>(reports.failures.single()).error)
        val result: RecordedFile = sink.finish().single()
        assertEquals(10, result.frames)
        assertEquals(false, result.complete)
        assertEquals((0 until 10).toList(), samplesOf(result.path))
    }

    @Test
    fun anEncodedOutputSplitsAndEveryPartDecodes() = runTest {
        val output = EncodedOutput(OutputId("a/b"), Codec.Flac())
        val sink: FileSink = open(output, SplitPolicy(maxDuration = 1.seconds))
        sink.write(0, ramp(0, 20_000))
        val result: List<RecordedFile> = sink.finish()
        assertEquals("/rec/r_1_t_a~2fb_p01.flac", result[0].path)
        assertEquals(listOf(16_000L, 4_000L), result.map { it.frames })
        assertContentEquals(IntArray(4_000) { 16_000 + it }, decodeFlac(files.bytes(result[1].path)).samples)
    }

    @Test
    fun aRefusedSecondTrackLeavesNothingBehind() = runTest {
        files.createDirectory("/rec/take_t1.wav")
        val factory = DefaultFileSinkFactory(
            files,
            CommonEncoderPort(),
            FilesView(files),
            StandardTestDispatcher(testScheduler),
        )
        val spec = FileSinkSpec(WavOutput(path = "/rec/take.wav"), FORMAT, 2, null, "/rec", "r")
        assertIs<FileSinkOpening.Refused>(factory.open(spec, reports))
        assertNull(files.metadata("/rec/take.wav"))
    }

    @Test
    fun anOutputIdCannotLeaveTheDirectory() = runTest {
        val sink: FileSink = open(EncodedOutput(OutputId("../up"), Codec.Flac()))
        assertEquals(listOf("/rec/r_1_t_~2e~2e~2fup_p01.flac"), sink.files.map { it.path })
        sink.finish()
    }

    // --- The real recorder over the real file outputs ---

    private fun TestScope.recorder(engine: ScriptedEngine): DefaultAudioRecorder = DefaultAudioRecorder(
        engine = engine,
        encoders = CommonEncoderPort(AnyEncoder),
        monitor = FakeMonitor(),
        fileSinks = DefaultFileSinkFactory(
            files,
            CommonEncoderPort(),
            FilesView(files),
            StandardTestDispatcher(testScheduler),
        ),
        fileSystem = FilesView(files),
        workerContext = StandardTestDispatcher(testScheduler),
        epochClock = EpochClock { 1_000 },
        fileNameToken = FileNameToken { "token" },
        timeSource = testTimeSource,
        owners = MicrophoneOwners(),
    )

    @Test
    fun aRecordingEndsInPlayableFilesOfTheSameValues() = runTest {
        val engine = ScriptedEngine()
        val recorder: DefaultAudioRecorder = recorder(engine)
        val outputs = listOf(WavOutput(), EncodedOutput(OutputId("flac"), Codec.Flac()))
        assertIs<RecorderResult.Success<*>>(recorder.prepare(request(outputs, SampleFormat.INT16)))
        recorder.start()
        engine.audio(FloatArray(300) { it / 1_000f })
        testScheduler.runCurrent()
        val result: RecordingResult =
            assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        assertEquals(listOf(300L, 300L), result.files.map { it.frames })
        val expected = ByteArray(600)
        WavCodec.encodePcm16(FloatArray(300) { it / 1_000f }, destination = expected)
        assertContentEquals(WavCodec.header(FORMAT, 600) + expected, files.bytes(result.files[0].path))
        assertContentEquals(
            IntArray(300) { WavCodec.run { toInteger(it / 1_000f, 32_768.0) } },
            decodeFlac(files.bytes(result.files[1].path)).samples,
        )
    }

    @Test
    fun cancelLeavesNoFileBehind() = runTest {
        val engine = ScriptedEngine()
        val recorder: DefaultAudioRecorder = recorder(engine)
        recorder.prepare(request(listOf(WavOutput(), EncodedOutput(OutputId("flac"), Codec.Flac()))))
        recorder.start()
        engine.audio(100)
        testScheduler.runCurrent()
        assertEquals(2, files.entries().keys.count { it.startsWith("/recordings/") })
        recorder.cancel()
        assertEquals(emptyList(), files.entries().keys.filter { it.startsWith("/recordings/") })
    }

    @Test
    fun aPartCompletedBeforeAFailureStaysCompleteInTheResult() = runTest {
        val engine = ScriptedEngine()
        val recorder: DefaultAudioRecorder = recorder(engine)
        val base: RecordingRequest = request(listOf(WavOutput()))
        val splitting = RecordingRequest(
            outputs = base.outputs,
            format = base.format,
            level = base.level,
            storage = base.storage,
            split = SplitPolicy(maxDuration = 1.seconds),
        )
        assertIs<RecorderResult.Success<*>>(recorder.prepare(splitting))
        recorder.start()
        engine.audio(17_000)
        testScheduler.runCurrent()
        val second: String = files.entries().keys.single { it.endsWith("_p02.wav") }
        files.failNext(FakeOperation.Write, FileError.NoSpace(second))
        engine.audio(100)
        testScheduler.runCurrent()
        val result: RecordingResult =
            assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        assertEquals(listOf(true, false), result.files.map { it.complete })
        assertNull(result.files[0].error)
        assertIs<OutputError.File>(result.files[1].error)
    }

    @Test
    fun aPartIsNeverOpenedASecondTime() = runTest {
        // An iOS file of class CompleteUnlessOpen cannot be opened again while the device is locked.
        val operations: MutableList<FakeOperation> = mutableListOf()
        files.beforeOperation = { operation, _ -> operations += operation }
        val sink: FileSink = open(WavOutput(), SplitPolicy(maxDuration = 1.seconds))
        sink.write(0, ramp(0, 16_500))
        sink.finish()
        val encoded: FileSink = open(EncodedOutput(OutputId("flac"), Codec.Flac()))
        encoded.write(0, ramp(0, 100))
        encoded.finish()
        assertTrue(FakeOperation.OpenForWrite !in operations, "$operations")
    }
}
