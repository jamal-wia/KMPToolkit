package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/** [PreparedRecording.audio]: buffered from prepare, completes with the recording, holds the whole pre-roll. */
@OptIn(ToolkitInternalApi::class)
class RecorderRecordingStreamTest {

    private suspend fun Harness.prepared(request: RecordingRequest): PreparedRecording =
        recorder.prepare(request).getOrNull()!!

    private fun Flow<AudioChunk>?.required(): Flow<AudioChunk> = assertNotNull(this)

    @Test
    fun aSecondConcurrentCollectionFailsAndASequentialOneDoesNot() = runTest {
        val harness = Harness(this)
        val audio = harness.prepared(request()).audio.required()
        // Undispatched: the first collector is in place before the second asks.
        val first = launch(start = CoroutineStart.UNDISPATCHED) { audio.collect {} }

        assertFailsWith<IllegalStateException> { audio.collect {} }

        first.cancel()
        first.join()
        // Release ends the stream, so the sequential collection completes.
        harness.recorder.release()
        audio.toList()
    }

    @Test
    fun chunksProducedBeforeTheFirstCollectionAreThereAndTheFlowCompletesAfterStop() = runTest {
        val harness = Harness(this)
        val prepared = harness.prepared(request())
        harness.recorder.start()
        harness.engine.audio(FloatArray(250) { it / 1024f })
        harness.settle()
        harness.recorder.stop()

        val chunks = prepared.audio.required().toList()

        assertEquals(250, chunks.sumOf { it.frameCount })
        assertEquals(0L, chunks.first().startFrame)
        assertTrue(chunks.all { it.droppedFrames == 0L })
    }

    @Test
    fun aChunkTellsItsTimeAndItsPcmAndTheResultTellsWhereStartWas() = runTest {
        val harness = Harness(this)
        val prepared = harness.prepared(request(preRollFrames = 160))
        harness.engine.audio(FloatArray(160) { 0.5f })
        harness.settle()
        harness.recorder.start()
        harness.engine.audio(FloatArray(100) { -1f })
        harness.settle()
        val result = harness.recorder.stop().getOrNull()!!

        val chunks = prepared.audio.required().toList()

        assertEquals(160L, result.preRollFrames)
        assertEquals(10.milliseconds, result.preRoll)
        assertEquals(16_000, chunks.first().sampleRate)
        assertEquals(chunks.first().startFrame + 100, chunks[1].startFrame)
        assertEquals(6_250.microseconds, chunks[1].startTime)
        assertEquals(16_384.toShort(), chunks.first().toShortArray().first())
        assertEquals(Short.MIN_VALUE, chunks.last().toShortArray().last())
        assertEquals(chunks.first().samples.size * 2, chunks.first().toPcm16LittleEndian().size)
    }

    @Test
    fun aRequestWithoutAStreamHasNoRecordingFlow() = runTest {
        val harness = Harness(this)
        val prepared = harness.prepared(
            RecordingRequest(
                outputs = RecordingOutputs(files = listOf(WavOutput())),
                storage = RecordingStorage(directoryPath = RECORDINGS),
            ),
        )

        assertNull(prepared.audio)
    }

    @Test
    fun cancelCompletesTheFlowAndDiscardsWhatWasNotTaken() = runTest {
        val harness = Harness(this)
        val prepared = harness.prepared(request())
        harness.recorder.start()
        harness.engine.audio(300)
        harness.settle()
        harness.recorder.cancel()

        assertTrue(prepared.audio.required().toList().isEmpty())
    }

    @Test
    fun releaseBeforeStartCompletesTheFlow() = runTest {
        val harness = Harness(this)
        val prepared = harness.prepared(request())
        harness.recorder.release()
        harness.settle()

        assertTrue(prepared.audio.required().toList().isEmpty())
    }

    @Test
    fun theWholePreRollReachesACollectorWithASmallBuffer() = runTest {
        val harness = Harness(this)
        val request = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput(bufferedChunks = 1)),
            format = CaptureFormat(sampleRate = 16_000, chunkDuration = 100.milliseconds),
            preRoll = 5.seconds,
        )
        val prepared = harness.prepared(request)
        harness.engine.audio(80_000)
        harness.settle()
        harness.recorder.start()
        harness.settle()
        harness.recorder.stop()

        val chunks = prepared.audio.required().toList()

        assertEquals(80_000, chunks.sumOf { it.frameCount })
        assertTrue(chunks.all { it.droppedFrames == 0L })
    }
}
