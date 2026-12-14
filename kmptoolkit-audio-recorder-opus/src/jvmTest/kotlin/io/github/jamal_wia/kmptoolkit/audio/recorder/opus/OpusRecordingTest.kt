@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.SplitPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.ScriptStep
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.ScriptedAudioInput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import io.github.jamal_wia.kmptoolkit.files.testing.FakeOperation
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

private const val RATE: Int = 16_000

/** Half a second of mono audio. */
private const val BLOCK: Int = 8_000

/** The whole recorder over a scripted microphone, with the add-on as its encoder. */
class OpusRecordingTest {

    private val opus = OutputId("opus")

    private fun tone(): FloatArray = FloatArray(BLOCK) { (0.4 * sin(2 * PI * 440 * it / RATE)).toFloat() }

    private fun request(split: SplitPolicy? = null): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(
            stream = StreamOutput(),
            files = listOf(EncodedOutput(opus, Codec.Opus()), WavOutput()),
        ),
        format = CaptureFormat(sampleRate = RATE),
        split = split,
    )

    private fun TestScope.recorder(input: ScriptedAudioInput, files: FakeFileAccess): AudioRecorder =
        createAudioRecorder(
            input,
            files,
            StandardTestDispatcher(testScheduler),
            testTimeSource,
            encoders = OpusEncoding.port,
        )

    /** Frames at 48 kHz that a player plays. */
    private fun played(file: ByteArray): Long {
        val pages: List<OggPage> = oggPages(file)
        assertEquals(4, pages.last().flags, "the stream is ended")
        assertTrue(pages.all { it.crcStored == it.crcComputed })
        return pages.last().granule - little(oggPackets(pages)[0], 10, 2)
    }

    @Test
    fun `opus and wav are written from one recording`() = runTest {
        val files = FakeFileAccess()
        val input = ScriptedAudioInput(List(4) { ScriptStep.Audio(tone()) })
        val recorder: AudioRecorder = recorder(input, files)

        assertIs<RecorderResult.Success<*>>(recorder.prepare(request()))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        input.play()
        runCurrent()
        val result: RecordingResult = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        recorder.release()

        val written = result.files.single { it.output == opus }
        assertTrue(written.complete)
        assertTrue(written.path.endsWith(".opus"), written.path)
        assertEquals(4L * BLOCK, written.frames)
        assertEquals(4L * BLOCK * 3, played(read(files, written.path)))
        assertEquals(2, result.files.size)
    }

    @Test
    fun `a split recording gives whole opus files`() = runTest {
        val files = FakeFileAccess()
        val input = ScriptedAudioInput(List(5) { ScriptStep.Audio(tone()) })
        val recorder: AudioRecorder = recorder(input, files)

        assertIs<RecorderResult.Success<*>>(recorder.prepare(request(SplitPolicy(maxDuration = 1.seconds))))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        input.play()
        runCurrent()
        val result: RecordingResult = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        recorder.release()

        val parts = result.files.filter { it.output == opus }
        assertEquals(listOf<Long>(RATE.toLong(), RATE.toLong(), BLOCK.toLong()), parts.map { it.frames })
        for (part in parts) assertEquals(part.frames * 3, played(read(files, part.path)), part.path)
    }

    @Test
    fun `a failed opus file leaves the live stream and the wav file going`() = runTest {
        val files = FakeFileAccess()
        val input = ScriptedAudioInput(
            List(4) { ScriptStep.Audio(tone()) } + ScriptStep.Hold + ScriptStep.Audio(tone()),
        )
        val recorder: AudioRecorder = recorder(input, files)
        val chunks: MutableList<AudioChunk> = mutableListOf()
        val events: MutableList<RecordingEvent> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.audio.collect { chunks += it } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.events.collect { events += it } }
        assertIs<RecorderResult.Success<*>>(recorder.prepare(request()))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        files.failNext(FakeOperation.Write, FileError.NoSpace("opus"), count = Int.MAX_VALUE) { it.endsWith(".opus") }

        input.play()
        runCurrent()
        input.play()
        runCurrent()
        val result: RecordingResult = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        recorder.release()

        val failed: RecordingEvent.OutputFailed = events.filterIsInstance<RecordingEvent.OutputFailed>().single()
        assertEquals(opus, failed.output)
        assertEquals(OutputError.Encoder("opus", platformCode = null), failed.error)
        assertEquals(5L * BLOCK, chunks.sumOf { it.frameCount.toLong() })
        assertEquals(5L * BLOCK, result.files.single { it.output != opus }.frames)
        assertTrue(!result.files.single { it.output == opus }.complete)
    }
}
