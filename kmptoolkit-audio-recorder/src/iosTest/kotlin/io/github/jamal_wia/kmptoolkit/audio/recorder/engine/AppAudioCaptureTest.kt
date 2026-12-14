@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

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
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioFrames
import kotlin.test.assertNull
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppAudioCaptureTest {

    private val control = Control()
    private val port = Port()
    private val sink = SinkFake()
    private var removed: Int = 0
    private var playerAudio: ((Any, AppAudioFrames) -> Unit)? = null
    private val mixed: MutableList<Float> = mutableListOf()
    private var block: (CaptureBlock) -> Unit = {}
    private var tapBroken: Boolean = false

    private val center = NSNotificationCenter()

    private val capture = capture(manages = true)

    private fun capture(manages: Boolean) = AppAudioCapture(
        managesAudioSession = manages,
        players = { onAudio ->
            playerAudio = onAudio
            val end: () -> Unit = { playerAudio = null }
            end
        },
        eventDispatcher = UnconfinedTestDispatcher(),
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = { _, _, onBlock ->
            check(!tapBroken) { "no mixer format" }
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

    private fun interruption(type: ULong) {
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to type),
        )
    }

    @Test
    fun anInterruption_isReportedAndResumingItMeasuresTheGap() = runTest {
        capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink)
        capture.start()
        block(CaptureBlock(FloatArray(480), 480, 1_000_000_000L))
        interruption(AVAudioSessionInterruptionTypeBegan)
        port.instances.single().stop()
        interruption(AVAudioSessionInterruptionTypeEnded)
        control.log.clear()
        assertEquals(EngineCallResult.Success, capture.resume())
        block(CaptureBlock(FloatArray(480), 480, 2_000_000_000L))

        assertTrue("activate" in control.log, control.log.toString())
        assertTrue(port.instances.single().isRunning)
        assertEquals(listOf(0L, 47_520L), sink.gaps)
        assertEquals(
            listOf(
                EngineEvent.FirstAudio,
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)),
                EngineEvent.InterruptionEnded(false),
                EngineEvent.FirstAudio,
            ),
            sink.events,
        )
    }

    @Test
    fun aFailureDuringAnInterruption_waitsForTheResume() = runTest {
        for (brokenTap in listOf(false, true)) {
            sink.events.clear()
            sink.audio.clear()
            capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink)
            capture.start()
            interruption(AVAudioSessionInterruptionTypeBegan)
            val instance = port.instances.last()
            instance.stop()
            if (brokenTap) tapBroken = true else instance.refuseStarts = 1
            port.changed()
            assertTrue(sink.events.none { it is EngineEvent.Died }, "brokenTap $brokenTap")

            tapBroken = false
            interruption(AVAudioSessionInterruptionTypeEnded)
            assertEquals(EngineCallResult.Success, capture.resume())
            block(audio())

            assertEquals(1, sink.audio.size)
            assertTrue(port.instances.last().isRunning)
            capture.close()
        }
    }

    @Test
    fun anAppOwnedSession_isNotTouched() = runTest {
        val unmanaged = capture(manages = false)
        val spec = EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3)
        assertIs<EngineOpenResult.Opened>(unmanaged.open(spec, sink))
        unmanaged.start()
        unmanaged.close()

        assertEquals(emptyList(), control.log)
    }

    @Test
    fun playerAudio_isAddedToTheMixerAsItArrives_andOnlyWhileRecording() = runTest {
        val spec = EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3)
        val recorded = object : EngineSink by sink {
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
                mixed += buffer.copyOfRange(offset, offset + frames * channelCount).toList()
            }
        }
        capture.open(spec, recorded)
        val player = Any()
        // Before the start nothing is kept.
        playerAudio?.invoke(player, AppAudioFrames(floatArrayOf(0.5f, 0.5f), 2, 48_000, 1))
        capture.start()
        playerAudio?.invoke(player, AppAudioFrames(floatArrayOf(0.25f, 0.25f, 0.25f), 3, 48_000, 1))
        block(CaptureBlock(floatArrayOf(0.125f, 0.125f), 2, 1L))
        block(CaptureBlock(floatArrayOf(0.125f, 0.125f), 2, 2L))
        capture.close()

        assertEquals(listOf(0.375f, 0.375f, 0.375f, 0.125f), mixed)
        assertNull(playerAudio)
    }

    @Test
    fun aStalledMixerKeepsTheNewestPlayerAudio_andNeverGrowsTheQueue() = runTest {
        val spec = EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3)
        val recorded = object : EngineSink by sink {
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
                mixed += buffer.copyOfRange(offset, offset + frames * channelCount).toList()
                assertEquals(0L, platformGapFrames)
            }
        }
        capture.open(spec, recorded)
        capture.start()
        val player = Any()
        // 100 buffers of one frame each arrive while the mixer tap is silent.
        repeat(100) { playerAudio?.invoke(player, AppAudioFrames(floatArrayOf(it / 128f), 1, 48_000, 1)) }
        block(CaptureBlock(FloatArray(100), 100, 1L))

        assertEquals(List(64) { (it + 36) / 128f } + List(36) { 0f }, mixed)
    }

    @Test
    fun aStereoMixerIsAveragedIntoAMonoRecording() = runTest {
        val spec = EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3)
        val recorded = object : EngineSink by sink {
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
                assertEquals(1, channelCount)
                mixed += buffer.copyOfRange(offset, offset + frames).toList()
            }
        }
        capture.open(spec, recorded)
        capture.start()
        block(CaptureBlock(floatArrayOf(1f, 0f, 0.5f, 0.25f), 2, 1L, channelCount = 2))

        assertEquals(listOf(0.5f, 0.375f), mixed)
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
