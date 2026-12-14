package io.github.jamal_wia.kmptoolkit.audio.recorder.internal

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelReading
import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelSettings
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessorOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingId
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LevelMeter
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LossyFanOut
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.ProcessorRunner
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.ChunkAssembler
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.FrameBlock
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PreRollRing
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.SoundTrigger
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.quantizeInPlace
import kotlin.math.log10
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PipelinePartsTest {

    @Test
    fun quantisationFollowsTheRule() {
        val values = floatArrayOf(
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1.5f, -1.5f,
            0.5f / 32768f, -0.5f / 32768f, 1.4f / 32768f, -1f,
        )
        val int16 = values.copyOf().also { quantizeInPlace(it, 0, it.size, SampleFormat.INT16) }
        val max = 32767f / 32768f
        assertContentEquals(
            floatArrayOf(0f, max, -1f, max, -1f, 1f / 32768f, -1f / 32768f, 1f / 32768f, -1f),
            int16,
        )
        val int24 = floatArrayOf(1f, 0.5f / 8388608f).also { quantizeInPlace(it, 0, 2, SampleFormat.INT24) }
        assertContentEquals(floatArrayOf(8388607f / 8388608f, 1f / 8388608f), int24)
        val float = floatArrayOf(Float.NaN, 2f, -2f, 0.3f).also { quantizeInPlace(it, 0, 4, SampleFormat.FLOAT32) }
        assertContentEquals(floatArrayOf(0f, 1f, -1f, 0.3f), float)
    }

    private class Chunk(val samples: FloatArray, val start: Long, val dropped: Long, val nanos: Long?)

    @Test
    fun assemblerCutsExactChunksWhateverTheBlockSizes() {
        val chunks = mutableListOf<Chunk>()
        val assembler = ChunkAssembler(1600, 1, 16_000) { s, p, d, t -> chunks += Chunk(s, p, d, t) }
        var value = 0
        var nanos = 1_000L
        for (size in listOf(0, 1, 511, 1600, 4096)) {
            assembler.append(FloatArray(size) { (value++).toFloat() }, nanos)
            nanos += size * 62_500L
        }
        assembler.flush()
        assertEquals(listOf(1600, 1600, 1600, 1408), chunks.map { it.samples.size })
        assertEquals(listOf(0L, 1600L, 3200L, 4800L), chunks.map { it.start })
        assertEquals(listOf(0L, 0L, 0L, 0L), chunks.map { it.dropped })
        assertContentEquals(FloatArray(6208) { it.toFloat() }, chunks.flatMap { it.samples.toList() }.toFloatArray())
        assertEquals(chunks.map { 1_000L + it.start * 62_500L }, chunks.map { it.nanos })
    }

    @Test
    fun assemblerClosesTheChunkAtAGapAndCountsIt() {
        val chunks = mutableListOf<Chunk>()
        val assembler = ChunkAssembler(10, 2, 16_000) { s, p, d, t -> chunks += Chunk(s, p, d, t) }
        assembler.append(FloatArray(8), null)
        assembler.gap(7)
        assembler.append(FloatArray(20), null)
        assertEquals(listOf(4, 10), chunks.map { it.samples.size / 2 })
        assertEquals(listOf(0L, 11L), chunks.map { it.start })
        assertEquals(listOf(0L, 7L), chunks.map { it.dropped })
        assertNull(chunks.last().nanos)
        assertEquals(21L, assembler.position)
    }

    @Test
    fun levelMeterReadsEveryWindowAndReportsSilenceAfterTheHold() {
        val readings = mutableListOf<LevelReading>()
        val silence = mutableListOf<Pair<Boolean, Long>>()
        val meter = LevelMeter(
            LevelSettings(window = 10.milliseconds, silenceHold = 20.milliseconds),
            sampleRate = 1_000,
            channelCount = 1,
            onReading = { readings += it },
            onSilence = { silent, position -> silence += silent to position },
        )
        meter.feed(FloatArray(10) { if (it % 2 == 0) 0.5f else -0.5f }, 0)
        meter.feed(FloatArray(25), 10)
        meter.feed(FloatArray(5) { 0.5f }, 35)
        assertEquals(listOf(0L, 10L, 20L, 30L), readings.map { it.position })
        assertEquals(20f * log10(0.5f), readings[0].peakDbfs)
        assertEquals(20f * log10(0.5f), readings[0].rmsDbfs)
        assertEquals(Float.NEGATIVE_INFINITY, readings[1].peakDbfs)
        assertEquals(0f, readings[1].normalized)
        assertEquals(listOf(true to 30L, false to 40L), silence)
    }

    private fun block(vararg values: Float, gap: Long = 0, nanos: Long? = null) =
        FrameBlock(0, values, 1, nanos, gap, 0)

    @Test
    fun ringKeepsTheNewestFramesAndDropsTheLossesBeforeItsFirst() {
        val ring = PreRollRing(1_000)
        ring.add(block(1f, 2f, 3f, gap = 5, nanos = 0), limitFrames = 4)
        ring.add(block(4f, 5f, 6f, gap = 2, nanos = 3_000_000), limitFrames = 4)
        val blocks = ring.drain()
        assertContentEquals(floatArrayOf(3f, 4f, 5f, 6f), blocks.flatMap { it.samples.toList() }.toFloatArray())
        assertEquals(listOf(0L, 2L), blocks.map { it.platformGapFrames })
        assertEquals(2_000_000L, blocks.first().captureTimeNanos)
        assertTrue(ring.drain().isEmpty())
    }

    @Test
    fun triggerFiresAtTheWindowThatCompletesTheHold() {
        val trigger = SoundTrigger(thresholdDbfs = -20f, holdFrames = 20, windowFrames = 10)
        assertEquals(SoundTrigger.NOT_FIRED, trigger.feed(FloatArray(10) { 0.5f }, 1))
        assertEquals(SoundTrigger.NOT_FIRED, trigger.feed(FloatArray(10), 1))
        assertEquals(0L, trigger.retainFrames)
        assertEquals(SoundTrigger.NOT_FIRED, trigger.feed(FloatArray(19) { 0.5f }, 1))
        assertEquals(19L, trigger.retainFrames)
        assertEquals(1, trigger.feed(FloatArray(5) { 0.5f }, 1))
    }

    @Test
    fun slowCollectorIsToldWhatItLostAndTheOthersLoseNothing() = runTest(UnconfinedTestDispatcher()) {
        val fanOut = LossyFanOut<Int>(keyOf = { it % 2 }, groupOf = { 0 }, weightOf = { it.toLong() }) { item, lost ->
            listOf(item * 1000 + lost.toInt())
        }
        val fast = mutableListOf<Int>()
        val slow = mutableListOf<Int>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        backgroundScope.launch { fanOut.items.collect { fast += it } }
        backgroundScope.launch {
            fanOut.items.collect {
                slow += it
                gate.await()
            }
        }
        for (item in 1..6) fanOut.offer(item, capacity = 2)
        gate.complete(Unit)
        // The first item was taken before the collector stopped; 2, 3 and 4 were evicted.
        assertEquals(listOf(1000, 5000 + 3, 6000 + 2 + 4), slow)
        assertEquals((1..6).map { it * 1000 }, fast)
    }

    @Test
    fun whatWasLostFromTheEndOfARecordingIsForgottenOnceTheNextOneDelivers() =
        runTest(UnconfinedTestDispatcher()) {
            // Items are (recording, number); a collector buffers one.
            val fanOut = LossyFanOut<Pair<String, Int>>(
                keyOf = { it.first },
                groupOf = { it.first },
                weightOf = { 1L },
            ) { item, lost -> listOf(item.first to (item.second * 10 + lost.toInt())) }
            val heard = mutableListOf<Pair<String, Int>>()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backgroundScope.launch {
                fanOut.items.collect {
                    heard += it
                    gate.await()
                }
            }
            fanOut.offer("a" to 1, capacity = 1)
            fanOut.offer("a" to 2, capacity = 1)
            fanOut.offer("b" to 1, capacity = 1)
            // Offered again only to show that nothing about "a" is remembered.
            fanOut.offer("a" to 3, capacity = 1)
            gate.complete(Unit)

            assertEquals(listOf("a" to 10, "a" to 30), heard)
        }

    @Test
    fun aThrowingProcessorIsRemovedAndTheOthersGoOn() {
        val calls = mutableListOf<String>()
        val failures = mutableListOf<OutputId>()
        val runner = ProcessorRunner(
            listOf(
                ProcessorOutput(OutputId("a")) { calls += "a" },
                ProcessorOutput(OutputId("b")) { error("broken") },
                ProcessorOutput(OutputId("c")) { calls += "c" },
            ),
        ) { id, _ -> failures += id }
        val chunk = AudioChunk(RecordingId("r"), 0, FloatArray(1), 1, 16_000, 0, 0, null)
        runner.process(chunk)
        runner.process(chunk)
        assertEquals(listOf("a", "c", "a", "c"), calls)
        assertEquals(listOf(OutputId("b")), failures)
    }

    @Test
    fun oneRecordingHoldsTheMicrophone() {
        val owners = MicrophoneOwners()
        val first = assertNotNull(owners.claim(RecordingId("first")))
        assertNull(owners.claim(RecordingId("second")))
        assertEquals(RecordingId("first"), owners.current)
        owners.release(first)
        val second = assertNotNull(owners.claim(RecordingId("second")))
        owners.release(first)
        assertEquals(RecordingId("second"), owners.current)
        owners.release(second)
        assertNull(owners.current)
    }
}
