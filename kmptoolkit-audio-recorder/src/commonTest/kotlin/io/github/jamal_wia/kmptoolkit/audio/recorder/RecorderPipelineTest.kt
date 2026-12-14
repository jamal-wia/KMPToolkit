package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.quantizeInPlace
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/** The audio path of the recorder: positions, losses, outputs. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderPipelineTest {

    private suspend fun Harness.record(request: RecordingRequest = request()) {
        assertTrue(recorder.prepare(request).isSuccess)
        assertTrue(recorder.start().isSuccess)
        settle()
    }

    private fun assertContinuous(chunks: List<AudioChunk>) {
        for ((previous, next) in chunks.zipWithNext()) {
            assertEquals(previous.startFrame + previous.frameCount + next.droppedFrames, next.startFrame)
        }
    }

    @Test
    fun everyOutputGetsTheSameAudioAndStopDeliversTheTail() = runTest {
        val processed = mutableListOf<Float>()
        val harness = Harness(this)
        harness.record(request(processors = listOf(ProcessorOutput(OutputId("p")) { processed += it.samples.toList() })))
        harness.engine.event(EngineEvent.FirstAudio)
        harness.engine.audio(0)
        harness.engine.audio(1)
        harness.engine.audio(511)
        harness.settle()
        assertEquals(List(5) { 100 }, harness.chunks.map { it.frameCount })
        assertEquals(32_000.microseconds, harness.recorder.elapsed.value)

        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(512L, result.frames)
        assertEquals(0L, result.lostFrames)
        assertEquals(RecorderState.Completed(result), harness.state)
        assertEquals(12, harness.chunks.last().frameCount)
        assertContinuous(harness.chunks)
        assertContentEquals(harness.stream, processed)
        assertContentEquals(harness.stream, harness.sinks.opened.single().written)
        assertEquals(listOf(0L), harness.events<RecordingEvent.InputStarted>().map { it.position })
    }

    @Test
    fun theStreamAndTheFileAgreeValueForValue() = runTest {
        for (format in SampleFormat.entries) {
            val random = Random(7)
            val signal = FloatArray(1_000) { random.nextFloat() * 3f - 1.5f }
            signal[1] = Float.NaN
            signal[2] = Float.POSITIVE_INFINITY
            signal[3] = Float.NEGATIVE_INFINITY
            val harness = Harness(this)
            harness.record(request(format = format))
            harness.engine.audio(signal)
            harness.recorder.stop()
            harness.settle()

            val expected = signal.copyOf().also { quantizeInPlace(it, 0, it.size, format) }.toList()
            assertEquals(expected, harness.stream, format.name)
            assertEquals(expected, harness.sinks.opened.single().written, format.name)
        }
    }

    @Test
    fun aPlatformGapIsReportedAtItsPositionInEveryOutput() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(FloatArray(150), nanos = 0)
        harness.engine.audio(FloatArray(100), gap = 40, nanos = 1_000_000_000)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(listOf(0L, 100L, 190L), harness.chunks.map { it.startFrame })
        assertEquals(listOf(0L, 0L, 40L), harness.chunks.map { it.droppedFrames })
        assertEquals(listOf<Long?>(0L, 6_250_000L, 1_000_000_000L), harness.chunks.map { it.captureTimeNanos })
        assertEquals(
            listOf(RecordingEvent.AudioLost(result.id, 150, 0, 40, LossCause.PLATFORM_OVERRUN)),
            harness.events<RecordingEvent.AudioLost>(),
        )
        assertEquals(40L, harness.sinks.opened.single().silence)
        assertEquals(290L, result.frames)
        assertEquals(40L, result.lostFrames)
    }

    @Test
    fun blocksThatDoNotFitTheQueueAreReportedExactly() = runTest {
        val harness = Harness(this, ingestCapacity = 4)
        harness.record()
        repeat(7) { harness.engine.audio(10) }
        harness.settle()
        harness.engine.audio(10)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(30L, result.lostFrames)
        assertEquals(80L, result.frames)
        assertEquals(
            listOf(RecordingEvent.AudioLost(result.id, 40, 0, 30, LossCause.INGEST_OVERFLOW)),
            harness.events<RecordingEvent.AudioLost>(),
        )
    }

    @Test
    fun aFailedFileDoesNotStopTheStream() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100)
        harness.settle()
        val sink = harness.sinks.opened.single()
        sink.listener.onFailed(OutputError.File(FileError.NoSpace("/recordings/a.wav")))
        sink.listener.onFailed(OutputError.File(FileError.NoSpace("/recordings/a.wav")))
        harness.engine.audio(100)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(1, harness.events<RecordingEvent.OutputFailed>().size)
        assertEquals(200, harness.stream.size)
        assertEquals(false, result.files.single().complete)
        assertEquals(OutputError.File(FileError.NoSpace("/recordings/a.wav")), result.files.single().error)
    }

    @Test
    fun lowSpaceClosesTheFilesAndKeepsTheStream() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100)
        harness.fileSystem.freeSpace = 1_000
        advanceTimeBy(2.seconds)
        harness.settle()
        harness.engine.audio(100)
        harness.settle()

        assertTrue(harness.sinks.opened.single().finished)
        assertEquals(listOf<OutputError>(OutputError.StorageLow), harness.events<RecordingEvent.OutputFailed>().map { it.error })
        assertTrue(harness.state is RecorderState.Recording)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()
        assertEquals(100, harness.sinks.opened.single().written.size)
        assertEquals(200, harness.stream.size)
        assertEquals(OutputError.StorageLow, result.files.single().error)
    }

    @Test
    fun preRollStartsTheRecordingAtFrameZero() = runTest {
        val harness = Harness(this)
        assertTrue(harness.recorder.prepare(request(preRollFrames = 160)).isSuccess)
        assertTrue(harness.state is RecorderState.Armed)
        harness.engine.audio(FloatArray(300) { it / 1024f })
        harness.settle()
        assertTrue(harness.chunks.isEmpty())
        harness.recorder.start()
        harness.engine.audio(FloatArray(40))
        harness.settle()
        assertEquals(2_500.microseconds, harness.recorder.elapsed.value)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(200L, result.frames)
        assertEquals(0L, harness.chunks.first().startFrame)
        assertEquals(140 / 1024f, harness.stream.first())
    }

    @Test
    fun theTriggerKeepsTheOnsetAndFiresAfterTheHold() = runTest {
        val harness = Harness(this)
        val trigger = StartTrigger.OnSound(thresholdDbfs = -20f, hold = 12_500.microseconds)
        harness.recorder.prepare(request(trigger = trigger, preRollFrames = 32))
        harness.recorder.start()
        assertTrue(harness.state is RecorderState.WaitingForSound)
        harness.engine.audio(FloatArray(500))
        harness.engine.audio(199)
        harness.settle()
        assertTrue(harness.events<RecordingEvent.TriggerFired>().isEmpty())
        harness.engine.audio(1)
        harness.settle()

        assertTrue(harness.state is RecorderState.Recording)
        assertEquals(1, harness.events<RecordingEvent.TriggerFired>().size)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()
        // 32 frames of pre-roll, then the 200 frames of sound from the first one.
        assertEquals(232L, result.frames)
        assertEquals(List(32) { 0f } + List(200) { 0.5f }, harness.stream)
    }

    @Test
    fun pausedAudioIsNotRecordedAndIsNotALoss() = runTest {
        val harness = Harness(this)
        harness.record(request(pause = PauseBehavior.KEEP_INPUT))
        harness.engine.audio(100)
        assertTrue(harness.recorder.pause().isSuccess)
        harness.engine.audio(70)
        harness.settle()
        val paused = harness.state as RecorderState.Paused
        assertEquals(6_250.microseconds, paused.elapsed)
        assertTrue(harness.recorder.resume().isSuccess)
        harness.engine.audio(100)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(200L, result.frames)
        assertEquals(0L, result.lostFrames)
        assertContinuous(harness.chunks)
        assertEquals(listOf("open", "start", "pause", "resume", "stop", "close"), harness.engine.calls)
    }

    @Test
    fun levelAndSilenceAreReadFromTheRecordedAudio() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100, 1f)
        harness.settle()
        assertEquals(1f, harness.recorder.level.value)
        harness.engine.audio(FloatArray(16_000))
        harness.settle()
        assertEquals(0f, harness.recorder.level.value)
        assertEquals(listOf(true to 16_100L), harness.events<RecordingEvent.SilenceChanged>().map { it.silent to it.position })
        harness.recorder.cancel()
    }

    @Test
    fun theMonitorHearsTheQuantisedMicrophoneOnlyWhileRecording() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request(format = SampleFormat.INT16, monitoring = Monitoring()))
        harness.engine.audio(1, 0.5f)
        harness.recorder.start()
        harness.engine.audio(FloatArray(2) { 0.3f })
        // Heard on the delivering thread, before the pipeline has run.
        assertEquals(List(2) { 9830f / 32768f }, harness.monitor.heard)
        harness.recorder.pause()
        harness.engine.audio(1, 0.5f)
        assertEquals(2, harness.monitor.heard.size)
        harness.recorder.cancel()
        assertEquals(false, harness.monitor.running)
    }

    @Test
    fun monitoringStopsWhilePausedAndReturnsOnResume() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request(monitoring = Monitoring()))
        assertEquals(0, harness.monitor.starts)
        harness.recorder.start()
        assertEquals(true, harness.monitor.running)
        harness.recorder.pause()
        assertEquals(false, harness.monitor.running)
        harness.recorder.resume()
        assertEquals(true, harness.monitor.running)
        assertEquals(2, harness.monitor.starts)
        harness.recorder.stop()
        assertEquals(false, harness.monitor.running)
    }

    @Test
    fun aFileTheExtensionCouldNotWriteIsToldAtItsPositionAndTheRecordingGoesOn() = runTest {
        val harness = Harness(this)
        harness.record(request())
        harness.engine.audio(FloatArray(4) { 0.25f })
        harness.settle()
        harness.engine.event(EngineEvent.ExtensionFileFailed)
        harness.settle()
        harness.engine.audio(FloatArray(2) { 0.25f })
        assertEquals(listOf(4L), harness.events<RecordingEvent.ExtensionFileFailed>().map { it.position })
        assertEquals(6L, harness.recorder.stop().getOrNull()?.frames)
    }

    @Test
    fun aLostMonitorIsStoppedAndToldWhileTheRecordingGoesOn() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request(monitoring = Monitoring()))
        harness.recorder.start()
        harness.engine.audio(FloatArray(4) { 0.25f })
        harness.settle()
        harness.monitor.lose()
        harness.monitor.lose()
        harness.settle()
        assertEquals(false, harness.monitor.running)
        assertEquals(listOf(4L), harness.events<RecordingEvent.MonitoringStopped>().map { it.position })
        harness.engine.audio(FloatArray(2) { 0.25f })
        assertEquals(4, harness.monitor.heard.size)
        assertEquals(6L, harness.recorder.stop().getOrNull()?.frames)
    }

    @Test
    fun aMonitorThatDoesNotComeBackIsToldAndTheReportOfAnEarlierStartIsIgnored() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request(monitoring = Monitoring()))
        harness.recorder.start()
        val earlier: () -> Unit = harness.monitor.lose
        harness.recorder.pause()
        harness.recorder.resume()
        earlier()
        harness.settle()
        assertEquals(true, harness.monitor.running)
        assertEquals(emptyList(), harness.events<RecordingEvent.MonitoringStopped>())
        harness.recorder.pause()
        harness.monitor.answer = Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        harness.recorder.resume()
        harness.settle()
        assertEquals(1, harness.events<RecordingEvent.MonitoringStopped>().size)
        assertTrue(harness.state is RecorderState.Recording)
        harness.recorder.cancel()
    }

    @Test
    fun aSecondRecordingStartsAgainFromZero() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(150)
        harness.recorder.stop()
        harness.chunks.clear()
        harness.record()
        assertNull(harness.chunks.firstOrNull())
        harness.engine.audio(100)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()
        assertEquals(100L, result.frames)
        assertEquals(0L, harness.chunks.single().startFrame)
    }

    @Test
    fun aSecondSourceThatStartsSecondsLaterIsStillLinedUp() = runTest {
        val harness = Harness(this)
        harness.record(separate())
        harness.engine.audio(FloatArray(100), nanos = 0)
        advanceTimeBy(5_000)
        harness.engine.audio(FloatArray(100), nanos = 5_000_000_000, track = 1)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(
            listOf(RecordingEvent.AudioLost(result.id, 0, 1, 80_000, LossCause.SOURCE_STALLED)),
            harness.events<RecordingEvent.AudioLost>(),
        )
    }

    @Test
    fun aSourceStampedByAnotherClockIsNotLinedUp() = runTest {
        val harness = Harness(this)
        harness.record(separate())
        harness.engine.audio(FloatArray(100), nanos = 0)
        harness.engine.audio(FloatArray(100), nanos = 3_600_000_000_000, track = 1)
        harness.recorder.stop()
        harness.settle()

        assertEquals(emptyList(), harness.events<RecordingEvent.AudioLost>())
    }

    @Test
    fun aSourceWithMoreChannelsThanAskedIsAveraged() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(floatArrayOf(0.5f, 0.25f, -0.5f, 0f), channels = 2)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(listOf(0.375f, -0.25f), harness.stream)
        assertEquals(2L, result.frames)
        assertEquals(0L, result.lostFrames)
    }

    private fun separate(): RecordingRequest = request(
        sources = AudioSources.combined(
            AudioSources.microphone(), AudioSources.deviceAudio(DeviceAudioScope.ThisApp), TrackLayout.Separate,
        ),
    )
}
