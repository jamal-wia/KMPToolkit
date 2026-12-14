@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppAudioCaptureTest {

    private val control = Control()
    private val port = Port()
    private val sink = SinkFake()
    private var removed: Int = 0
    private var block: (CaptureBlock) -> Unit = {}

    private val capture = AppAudioCapture(
        session = newAudioSessionCoordinator(control, NSNotificationCenter()),
        host = newAudioEngineHost(port),
        platform = { _, _, _, onBlock ->
            block = onBlock
            object : InputTap {
                override val deviceSampleRate: Int = 48_000
                override val deviceChannelCount: Int = 2
                override fun remove() { removed++ }
            }
        },
    )

    private fun request(sources: AudioSources) = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(WavOutput(path = "/tmp/a.wav"))),
        sources = sources,
    )

    private fun audio() = CaptureBlock(FloatArray(480), 480, 1L)

    @Test
    fun thisApp_isRecordedFromTheMixerOnAPlaybackSession() = runTest {
        val opened = assertIs<EngineOpenResult.Opened>(
            capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink),
        )
        block(audio())
        capture.start()
        block(audio())
        capture.pause()
        block(audio())
        capture.close()
        block(audio())

        assertEquals(InputKind.DEVICE_AUDIO, opened.input?.kind)
        assertEquals("configure PLAYBACK DEFAULT hfp=false", control.log.first())
        assertEquals(listOf("3:480:1"), sink.audio)
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), sink.events)
        assertEquals(1, removed)
        assertTrue("restore" in control.log)
    }

    @Test
    fun otherScopes_areRefused() = runTest {
        val result = capture.open(
            EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.System)), 1),
            sink,
        )

        assertIs<RecorderError.UnsupportedSource>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(emptyList(), control.log)
    }
}
