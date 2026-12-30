@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import kotlin.test.assertFalse
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.captureTimeOnClock
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.Harness
import io.github.jamal_wia.kmptoolkit.audio.recorder.LossCause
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
import kotlin.math.log10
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
        // 60 dB below the 0.354 RMS of the input tone.
        assertTrue(rms(out) < 0.000354, "rms ${rms(out)}")
    }

    @Test
    fun aToneJustAboveTheNewNyquistFrequencyDoesNotFoldBack() {
        val out: FloatArray = convert(tone(48_000, 48_000, 8_500.0), 48_000, 16_000, 1_000)
        // 40 dB below the input tone.
        assertTrue(rms(out) < 0.00354, "rms ${rms(out)}")
    }

    /** The gain in decibels of a tone of [frequency] taken from [from] to 16 kHz, measured away from the edges. */
    private fun gainAt(frequency: Double, from: Int): Double {
        val out: FloatArray = convert(tone(from, from, frequency), from, 16_000, 1_000)
        // The RMS of a full sine of amplitude 0.5.
        return 20.0 * log10(rms(out) / (0.5 / sqrt(2.0)))
    }

    @Test
    fun aSixteenKilohertzOutputIsFlatToSevenKilohertz() {
        for (from in listOf(48_000, 44_100)) {
            for (frequency in listOf(100.0, 1_000.0, 4_000.0, 6_000.0, 6_500.0, 6_800.0, 7_000.0)) {
                val gain: Double = gainAt(frequency, from)
                assertTrue(abs(gain) < 0.1, "$from: $frequency Hz at $gain dB")
            }
        }
    }

    @Test
    fun nothingAboveEightKilohertzReachesASixteenKilohertzOutput() {
        for (from in listOf(48_000, 44_100)) {
            for (frequency in listOf(8_050.0, 8_500.0, 9_000.0, 12_000.0, 15_000.0, 20_000.0)) {
                val gain: Double = gainAt(frequency, from)
                assertTrue(gain < -70.0, "$from: $frequency Hz at $gain dB")
            }
        }
    }

    @Test
    fun aToneOfSpeechKeepsItsLevel() {
        val out: FloatArray = convert(tone(48_000, 48_000, 6_000.0), 48_000, 16_000, 1_000)
        val gainDecibels: Double = 20.0 * log10(rms(out) / rms(tone(16_000, 16_000, 6_000.0)))
        assertTrue(abs(gainDecibels) < 1.0, "gain $gainDecibels dB")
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
    fun smallGapsOfAResampledTrackAreNotLostToRounding() = runTest {
        val messages: Channel<PipelineMessage> = Channel(Channel.UNLIMITED)
        val ingest = FrameIngest(1, SampleFormat.FLOAT32, 1, messages, 64, monitor = {}, onEvent = { _, _ -> })
        ingest.resample(48_000, 16_000)
        repeat(30) { ingest.onAudio(1, 0, tone(480, 48_000, 440.0), 0, 480, 1, CapturePrecision.FLOAT32, null, 1) }
        var gap = 0L
        while (true) {
            val message = messages.tryReceive().getOrNull() ?: break
            gap += assertIs<PipelineMessage.Audio>(message).block.platformGapFrames
        }
        assertEquals(10, gap)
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
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 100)
        assertNone(mixer.add(0, floatArrayOf(0.25f, 0.75f, 0.5f), captureNanos = 0))
        val first: Mixed = mixer.add(1, floatArrayOf(0.25f, 0.75f), captureNanos = 0).single()
        assertEquals(0, first.position)
        assertContentEquals(floatArrayOf(0.5f, 1f), first.samples)
        val last: Mixed = mixer.drain().single()
        assertEquals(2, last.position)
        assertContentEquals(floatArrayOf(0.5f), last.samples)
        assertEquals(listOf(Triple(1, 2L, 1L)), last.gaps.map { Triple(it.track, last.position + it.offset, it.frames) })
    }

    @Test
    fun aStalledTrackDoesNotHoldBackTheOtherAndItsLateAudioIsDropped() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 2)
        val mixed: Mixed = mixer.add(0, FloatArray(5) { 0.1f }, captureNanos = 0).single()
        assertEquals(3, mixed.samples.size)
        // Told once, when the track is back.
        assertEquals(emptyList(), mixed.gaps)
        assertNone(mixer.add(1, FloatArray(3) { 0.2f }, captureNanos = 0))
        val next: Mixed = mixer.add(1, floatArrayOf(0.2f), captureNanos = 0).single()
        assertContentEquals(floatArrayOf(0.3f), next.samples)
        assertEquals(listOf(Triple(1, 0L, 3L)), next.gaps.map { Triple(it.track, next.position + it.offset, it.frames) })
    }

    @Test
    fun platformGapsKeepTheAlignment() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 100)
        mixer.add(0, floatArrayOf(0.5f, 0.5f, 0.5f), captureNanos = 0)
        val mixed: Mixed = mixer.add(1, floatArrayOf(0.25f), captureNanos = 0, gapFrames = 2).single()
        assertContentEquals(floatArrayOf(0.5f, 0.5f, 0.75f), mixed.samples)
    }

    @Test
    fun aTrackThatStartedLaterIsPrecededBySilence() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 500, startWaitFrames = 2_000)
        assertNone(mixer.add(0, FloatArray(400) { 0.25f }, captureNanos = 0))
        val mixed: Mixed = mixer.add(1, FloatArray(100) { 0.5f }, captureNanos = 300_000_000).single()
        assertEquals(400, mixed.samples.size)
        assertEquals(0.25f, mixed.samples[299])
        assertEquals(0.75f, mixed.samples[300])
        assertEquals(listOf(Triple(1, 0L, 300L)), mixed.gaps.map { Triple(it.track, it.offset, it.frames) })
    }

    @Test
    fun theHeadOfATrackThatStartedEarlierIsDropped() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 500)
        assertNone(mixer.add(0, FloatArray(100) { 0.25f }, captureNanos = 300_000_000))
        val device = FloatArray(400) { if (it < 300) 0.125f else 0.5f }
        val mixed: Mixed = mixer.add(1, device, captureNanos = 0).single()
        assertContentEquals(FloatArray(100) { 0.75f }, mixed.samples)
        assertEquals(emptyList(), mixed.gaps)
    }

    @Test
    fun withoutCaptureTimesTheArrivalsAlignTheTracks() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 500, startWaitFrames = 2_000)
        // 100 frames that arrived at 100 ms began at 0; 100 frames that arrived at 130 ms began at 30 ms.
        assertNone(mixer.add(0, FloatArray(100) { 0.25f }, arrivalNanos = 100_000_000))
        val mixed: Mixed = mixer.add(1, FloatArray(100) { 0.5f }, arrivalNanos = 130_000_000).single()
        assertEquals(0.25f, mixed.samples[29])
        assertEquals(0.75f, mixed.samples[30])
    }

    @Test
    fun aLongInterruptionIsMixedInBoundedPieces() {
        val mixer = TrackMixer(1, sampleRate = 1_000, maxSkewFrames = 500)
        mixer.add(0, FloatArray(1) { 0f }, captureNanos = 0)
        mixer.add(1, FloatArray(1) { 0f }, captureNanos = 0)
        mixer.add(0, FloatArray(1) { 0f }, gapFrames = 10_000, cause = LossCause.INTERRUPTION)
        val mixed: List<Mixed> =
            mixer.add(1, FloatArray(1) { 0f }, gapFrames = 10_000, cause = LossCause.INTERRUPTION)
        assertEquals(10_001L, mixed.sumOf { it.samples.size.toLong() })
        assertTrue(mixed.all { it.samples.size <= 1_000 })
        assertEquals(
            listOf(LossCause.INTERRUPTION, LossCause.INTERRUPTION),
            mixed.flatMap { it.gaps }.map { it.cause },
        )
    }

    private fun assertNone(mixed: List<Mixed>) = assertEquals(0, mixed.size)

    @Test
    fun captureTimesOfDifferentClocksAreNotBelieved() {
        val hour = 3_600_000_000_000L
        val mixer = TrackMixer(1, 1_000, maxSkewFrames = 500, startWaitFrames = 2_000, gains = floatArrayOf(1f, 1f))
        val mixed: MutableList<Float> = mutableListOf()
        fun take(stretches: List<Mixed>) = stretches.forEach { mixed += it.samples.toList() }
        take(mixer.add(0, FloatArray(100) { 0.25f }, captureNanos = 0L, arrivalNanos = 100_000_000L))
        take(mixer.add(1, FloatArray(100) { 0.5f }, captureNanos = hour, arrivalNanos = 100_000_000L))
        take(mixer.drain())
        assertEquals(List(100) { 0.75f }, mixed)
        assertTrue(captureTimeOnClock(captureNanos = 2_000_000_000L, arrivalNanos = 0L))
        assertFalse(captureTimeOnClock(captureNanos = 0L, arrivalNanos = 2_000_000_001L))
    }
}
