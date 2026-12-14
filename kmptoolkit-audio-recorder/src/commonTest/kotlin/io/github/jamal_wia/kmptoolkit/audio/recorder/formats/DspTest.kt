@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.Harness
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.Mixed
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.Resampler
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.TrackMixer
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.FrameIngest
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineMessage
import io.github.jamal_wia.kmptoolkit.audio.recorder.request
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest

private fun tone(frames: Int, rate: Int, frequency: Double): FloatArray =
    FloatArray(frames) { (sin(2.0 * PI * frequency * it / rate) * 0.5).toFloat() }

private fun convert(input: FloatArray, from: Int, to: Int, step: Int): FloatArray {
    val resampler = Resampler(from, to, 1)
    val out = mutableListOf<Float>()
    var at = 0
    while (at < input.size) {
        val frames: Int = minOf(step, input.size - at)
        out += resampler.process(input, at, frames).toList()
        at += frames
    }
    out += resampler.flush().toList()
    return out.toFloatArray()
}

private fun rms(samples: FloatArray): Double {
    var sum = 0.0
    for (i in 200 until samples.size - 200) sum += samples[i] * samples[i]
    return sqrt(sum / (samples.size - 400))
}

class ResamplerTest {
    @Test
    fun aToneKeepsItsPlaceAndLevelInBothDirections() {
        for ((from, to) in listOf(48_000 to 16_000, 44_100 to 48_000, 16_000 to 48_000)) {
            val out: FloatArray = convert(tone(from, from, 440.0), from, to, 480)
            assertEquals(to, out.size)
            val expected: FloatArray = tone(to, to, 440.0)
            for (i in 200 until to - 200) assertTrue(abs(out[i] - expected[i]) < 0.002f, "$from->$to at $i")
        }
    }

    @Test
    fun whatTheNewRateCannotHoldIsSuppressed() {
        val out: FloatArray = convert(tone(48_000, 48_000, 14_000.0), 48_000, 16_000, 1_000)
        assertTrue(rms(out) < 0.005, "rms ${rms(out)}")
    }

    @Test
    fun theResultDoesNotDependOnHowTheInputIsCut() {
        val input: FloatArray = tone(4_410, 44_100, 1_000.0)
        assertContentEquals(convert(input, 44_100, 16_000, 4_410), convert(input, 44_100, 16_000, 7))
    }

    @Test
    fun theIngestConvertsForTheWholeRecording() = runTest {
        val messages: Channel<PipelineMessage> = Channel(Channel.UNLIMITED)
        val ingest = FrameIngest(1, SampleFormat.FLOAT32, 1, messages, 64, monitor = {}, onEvent = { _, _ -> })
        ingest.resample(48_000, 16_000)
        ingest.onAudio(1, 0, tone(4_800, 48_000, 440.0), 0, 4_800, 1, CapturePrecision.FLOAT32, null, 480)
        ingest.flushResampler()
        var frames = 0
        var gap = 0L
        while (true) {
            val message = messages.tryReceive().getOrNull() ?: break
            val audio: PipelineMessage.Audio = assertIs<PipelineMessage.Audio>(message)
            frames += audio.block.frameCount
            gap += audio.block.platformGapFrames
        }
        assertEquals(1_600, frames)
        assertEquals(160, gap)
    }

    @Test
    fun aRecordingFromAnotherRateComesOutAtTheRequestedOne() = runTest {
        val harness = Harness(this)
        harness.engine.resampledFrom = 48_000
        harness.recorder.prepare(request())
        harness.recorder.start()
        harness.engine.audio(tone(4_800, 48_000, 440.0))
        harness.settle()
        val result = assertIs<RecorderResult.Success<RecordingResult>>(harness.recorder.stop()).value
        harness.settle()
        assertEquals(1_600, result.frames)
        assertEquals(1_600, harness.stream.size)
        assertEquals(48_000, result.format.resampledFrom)
        assertNull(harness.chunks.firstOrNull { it.droppedFrames > 0 })
    }
}

class TrackMixerTest {
    @Test
    fun tracksAreAddedByPositionAndClipped() {
        val mixer = TrackMixer(1, maxSkewFrames = 100)
        assertNull(mixer.add(0, floatArrayOf(0.25f, 0.75f, 0.5f)))
        val first: Mixed = checkNotNull(mixer.add(1, floatArrayOf(0.25f, 0.75f)))
        assertEquals(0, first.position)
        assertContentEquals(floatArrayOf(0.5f, 1f), first.samples)
        val last: Mixed = checkNotNull(mixer.drain())
        assertEquals(2, last.position)
        assertContentEquals(floatArrayOf(0.5f), last.samples)
        assertEquals(listOf(Triple(1, 2L, 1L)), last.gaps.map { Triple(it.track, it.position, it.frames) })
    }

    @Test
    fun aStalledTrackDoesNotHoldBackTheOtherAndItsLateAudioIsDropped() {
        val mixer = TrackMixer(1, maxSkewFrames = 2)
        val mixed: Mixed = checkNotNull(mixer.add(0, FloatArray(5) { 0.1f }))
        assertEquals(3, mixed.samples.size)
        assertEquals(listOf(1 to 3L), mixed.gaps.map { it.track to it.frames })
        assertNull(mixer.add(1, FloatArray(3) { 0.2f }))
        val next: Mixed = checkNotNull(mixer.add(1, floatArrayOf(0.2f)))
        assertContentEquals(floatArrayOf(0.3f), next.samples)
    }

    @Test
    fun platformGapsKeepTheAlignment() {
        val mixer = TrackMixer(1, maxSkewFrames = 100)
        mixer.add(0, floatArrayOf(0.5f, 0.5f, 0.5f))
        val mixed: Mixed = checkNotNull(mixer.add(1, floatArrayOf(0.25f), gapFrames = 2))
        assertContentEquals(floatArrayOf(0.5f, 0.5f, 0.75f), mixed.samples)
    }
}
