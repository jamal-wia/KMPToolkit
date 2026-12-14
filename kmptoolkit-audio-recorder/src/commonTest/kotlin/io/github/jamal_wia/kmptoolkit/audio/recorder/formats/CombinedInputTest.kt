@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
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
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

private fun request(layout: TrackLayout): RecordingRequest = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput()),
    sources = AudioSources.combined(
        AudioSources.microphone(),
        AudioSources.deviceAudio(DeviceAudioScope.entries.first()),
        layout,
    ),
)

class CombinedInputEngineTest {
    private val microphone = ScriptedEngine()
    private val device = ScriptedEngine()
    private val engine = CombinedInputEngine(microphone, device)
    private val sink = Delivered()

    private suspend fun open(layout: TrackLayout) {
        assertIs<EngineOpenResult.Opened>(engine.open(EngineOpenSpec(request(layout), 0), sink))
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
    fun mixedSourcesBecomeOneTrackWithItsGains() = runTest {
        open(TrackLayout.Mixed(microphoneGain = 0.5f, deviceGain = 1f))
        microphone.audio(floatArrayOf(0.5f, 0.5f, 0.5f))
        device.audio(floatArrayOf(0.25f, 1f))
        device.event(EngineEvent.FirstAudio)
        engine.stop()
        assertEquals(listOf(0 to listOf(0.5f, 1f), 0 to listOf(0.25f)), sink.audio)
        assertEquals(emptyList(), sink.events)
    }

    @Test
    fun aRefusedDeviceSourceClosesTheMicrophone() = runTest {
        device.openRefusal = RecorderError.PermissionDenied
        val result = engine.open(EngineOpenSpec(request(TrackLayout.Separate), 0), sink)
        assertIs<EngineOpenResult.Refused>(result)
        assertEquals(listOf("open", "close"), microphone.calls)
    }
}
