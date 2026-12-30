@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.Harness
import io.github.jamal_wia.kmptoolkit.audio.recorder.LossCause
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.ScriptedEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.CombinedInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.request
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

private class Delivered : EngineSink {
    val audio: MutableList<Pair<Int, List<Float>>> = mutableListOf()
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
        audio += track to buffer.copyOfRange(offset, offset + frames * channelCount).toList()
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        events += track to event
    }
}

private fun engineRequest(layout: TrackLayout): RecordingRequest = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput()),
    sources = AudioSources.combined(
        AudioSources.microphone(),
        AudioSources.deviceAudio(DeviceAudioScope.System),
        layout,
    ),
)

class CombinedInputEngineTest {
    private val microphone = ScriptedEngine()
    private val device = ScriptedEngine()
    private val engine = CombinedInputEngine(microphone, device)
    private val sink = Delivered()

    @Test
    fun beforeABroadcast_otherAppsMayOnlyBeMixed() = runTest {
        // A platform source has no scope: what it captures is other apps' audio, which a pause would silence.
        val broadcast = object : DeviceSources() {}
        val request = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            sources = AudioSources.combined(AudioSources.microphone(), broadcast, TrackLayout.Mixed()),
            playback = PlaybackPolicy(),
        )
        microphone.supportAnswer = { ScriptedEngine.report(playback = Support.Supported) }

        assertIs<Support.No>(engine.support(request).playback)
    }

    private suspend fun open(layout: TrackLayout) {
        assertIs<EngineOpenResult.Opened>(engine.open(EngineOpenSpec(engineRequest(layout), 0), sink))
        engine.start()
    }

    @Test
    fun separateTracksAreNumbered() = runTest {
        open(TrackLayout.Separate)
        microphone.audio(floatArrayOf(0.1f))
        device.audio(floatArrayOf(0.2f))
        microphone.event(EngineEvent.FirstAudio)
        device.event(EngineEvent.FirstAudio)
        assertEquals(listOf(0 to listOf(0.1f), 1 to listOf(0.2f)), sink.audio)
        assertEquals(listOf(0, 1), sink.events.map { it.first })
    }

    @Test
    fun aMixIsStartedOnceByTheMicrophone() = runTest {
        open(TrackLayout.Mixed())
        microphone.event(EngineEvent.FirstAudio)
        device.event(EngineEvent.FirstAudio)
        assertEquals(listOf<Pair<Int, EngineEvent>>(0 to EngineEvent.FirstAudio), sink.events)
    }

    @Test
    fun mixedSourcesBecomeOneTrackWithItsGains() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(mixedRequest(TrackLayout.Mixed(microphoneGain = 0.5f, deviceGain = 1f)))
        harness.recorder.start()
        microphone.audio(floatArrayOf(0.5f, 0.5f, 0.5f), nanos = 0)
        device.audio(floatArrayOf(0.25f, 1f), nanos = 0)
        harness.settle()
        val result = assertIs<RecorderResult.Success<RecordingResult>>(harness.recorder.stop()).value
        harness.settle()
        assertEquals(listOf(0.5f, 1f, 0.25f), harness.stream)
        assertEquals(3L, result.frames)
        assertEquals(emptyList(), harness.events<RecordingEvent.AudioLost>())
    }

    @Test
    fun aMonoMicrophoneAndAStereoDeviceMixIntoTheRequestedMono() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(mixedRequest(TrackLayout.Mixed()))
        harness.recorder.start()
        microphone.audio(floatArrayOf(0.25f, 0.25f), nanos = 0)
        device.audio(floatArrayOf(0.5f, 0.25f, 0f, 0.5f), nanos = 0, channels = 2)
        harness.settle()
        harness.recorder.stop()
        harness.settle()

        assertEquals(listOf(0.625f, 0.5f), harness.stream)
    }

    @Test
    fun aSourceThatStartedLaterIsAlignedAndTheMissingAudioReported() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(mixedRequest(TrackLayout.Mixed()))
        harness.recorder.start()
        microphone.audio(FloatArray(6_400) { 0.25f }, nanos = 0)
        device.audio(FloatArray(1_600) { 0.5f }, nanos = 300_000_000)
        harness.settle()
        harness.recorder.stop()
        harness.settle()
        assertEquals(6_400, harness.stream.size)
        assertEquals(0.25f, harness.stream[4_799])
        assertEquals(0.75f, harness.stream[4_800])
        val lost: RecordingEvent.AudioLost = harness.events<RecordingEvent.AudioLost>().single()
        assertEquals(1, lost.track)
        assertEquals(4_800L, lost.frames)
        assertEquals(LossCause.SOURCE_STALLED, lost.cause)
    }

    @Test
    fun aSourceThatStoppedForAWhileLosesNothingAfterwards() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(mixedRequest(TrackLayout.Mixed()))
        harness.recorder.start()
        // Five seconds in blocks of 100 ms; the device delivers nothing from the second to the fourth second.
        for (step in 0 until 50) {
            val nanos: Long = step * 100_000_000L
            // A block arrives when its audio has been captured: the two clocks are one.
            if (step > 0) advanceTimeBy(100)
            microphone.audio(FloatArray(1_600) { 0.25f }, nanos = nanos)
            if (step < 10 || step >= 40) device.audio(FloatArray(1_600) { 0.5f }, nanos = nanos)
            harness.settle()
        }
        harness.recorder.stop()
        harness.settle()
        assertEquals(80_000, harness.stream.size)
        assertEquals(List(16_000) { 0.75f }, harness.stream.subList(0, 16_000))
        assertEquals(List(48_000) { 0.25f }, harness.stream.subList(16_000, 64_000))
        assertEquals(List(16_000) { 0.75f }, harness.stream.subList(64_000, 80_000))
        val lost: RecordingEvent.AudioLost = harness.events<RecordingEvent.AudioLost>().single()
        assertEquals(1, lost.track)
        assertEquals(16_000L, lost.position)
        assertEquals(48_000L, lost.frames)
    }

    @Test
    fun aStallThatBeganBeforeTheRecordingIsReportedFromFrameZero() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(mixedRequest(TrackLayout.Mixed(), preRollFrames = 8_000))
        for (step in 0 until 30) {
            microphone.audio(FloatArray(1_600) { 0.25f }, nanos = step * 100_000_000L)
            harness.settle()
        }
        harness.recorder.start()
        microphone.audio(FloatArray(1_600) { 0.25f }, nanos = 3_000_000_000L)
        harness.settle()
        val result = assertIs<RecorderResult.Success<RecordingResult>>(harness.recorder.stop()).value
        harness.settle()
        val lost: RecordingEvent.AudioLost = harness.events<RecordingEvent.AudioLost>().single()
        assertEquals(0L, lost.position)
        assertEquals(result.frames, lost.frames)
    }

    @Test
    fun separateTracksShareOneTimeLine() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(separateRequest())
        harness.recorder.start()
        microphone.audio(FloatArray(6_400) { 0.25f }, nanos = 0)
        device.audio(FloatArray(1_600) { 0.5f }, nanos = 300_000_000, track = 0)
        harness.settle()
        harness.recorder.stop()
        harness.settle()
        val late: List<AudioChunk> = harness.chunks.filter { it.track == 1 }
        assertEquals(4_800L, late.first().startFrame)
        assertEquals(4_800L, late.first().droppedFrames)
        assertEquals(List(1_600) { 0.5f }, late.flatMap { it.samples.toList() })
        val lost: RecordingEvent.AudioLost = harness.events<RecordingEvent.AudioLost>().single()
        assertEquals(1, lost.track)
        assertEquals(0L, lost.position)
        assertEquals(4_800L, lost.frames)
    }

    @Test
    fun separateTracksStartAtOneInstantAfterThePreRoll() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(separateRequest(preRollFrames = 3_200))
        // A sample is its own capture position, so that equal values mean the same instant.
        fun ramp(from: Int): FloatArray = FloatArray(1_600) { (from + it) / 100_000f }
        for (step in 0 until 10) {
            microphone.audio(ramp(step * 1_600), nanos = step * 100_000_000L)
            // 50 ms behind the microphone's blocks.
            device.audio(ramp(800 + step * 1_600), nanos = 50_000_000L + step * 100_000_000L)
            harness.settle()
        }
        harness.recorder.start()
        harness.settle()
        harness.recorder.stop()
        harness.settle()
        val first: Float = 13_600 / 100_000f
        assertEquals(first, harness.chunks.first { it.track == 0 }.samples.first())
        assertEquals(first, harness.chunks.first { it.track == 1 }.samples.first())
        assertEquals(emptyList(), harness.events<RecordingEvent.AudioLost>())
    }

    @Test
    fun separateTracksAreAlignedAgainAfterAPause() = runTest {
        val harness = Harness(this, input = engine)
        harness.recorder.prepare(separateRequest())
        harness.recorder.start()
        microphone.audio(FloatArray(1_600) { 0.25f }, nanos = 0)
        device.audio(FloatArray(800) { 0.5f }, nanos = 0, track = 0)
        harness.settle()
        harness.recorder.pause()
        harness.settle()
        harness.recorder.resume()
        microphone.audio(FloatArray(1_600) { 0.25f }, nanos = 5_000_000_000L)
        device.audio(FloatArray(1_600) { 0.5f }, nanos = 5_000_000_000L)
        harness.settle()
        harness.recorder.stop()
        harness.settle()
        for (track in 0..1) {
            val chunks: List<AudioChunk> = harness.chunks.filter { it.track == track }
            val resumed: AudioChunk = chunks.first { it.startFrame >= 1_600 }
            assertEquals(1_600L, resumed.startFrame, "track $track")
            assertEquals(if (track == 0) 0.25f else 0.5f, resumed.samples.first(), "track $track")
            assertEquals(3_200L, chunks.last().let { it.startFrame + it.frameCount }, "track $track")
        }
        assertEquals(emptyList(), harness.events<RecordingEvent.AudioLost>())
    }

    private fun separateRequest(preRollFrames: Int = 0): RecordingRequest = request(
        files = emptyList(),
        sources = AudioSources.combined(
            AudioSources.microphone(),
            AudioSources.deviceAudio(DeviceAudioScope.System),
            TrackLayout.Separate,
        ),
        preRollFrames = preRollFrames,
    )

    private fun mixedRequest(layout: TrackLayout.Mixed, preRollFrames: Int = 0): RecordingRequest = request(
        preRollFrames = preRollFrames,
        files = emptyList(),
        sources = AudioSources.combined(
            AudioSources.microphone(),
            AudioSources.deviceAudio(DeviceAudioScope.System),
            layout,
        ),
    )

    @Test
    fun aRefusedDeviceSourceClosesTheMicrophone() = runTest {
        device.openRefusal = RecorderError.PermissionDenied
        val result = engine.open(EngineOpenSpec(engineRequest(TrackLayout.Separate), 0), sink)
        assertIs<EngineOpenResult.Refused>(result)
        assertEquals(listOf("open", "close"), microphone.calls)
    }
}
