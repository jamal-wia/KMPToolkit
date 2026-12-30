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
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonRouteDisconnected
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioFrames
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioSubscription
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

    private fun capture(manages: Boolean, scheduler: TestCoroutineScheduler? = null) = AppAudioCapture(
        managesAudioSession = manages,
        players = {
            val queued: MutableList<Pair<Any, AppAudioFrames>> = mutableListOf()
            playerAudio = { source, audio -> queued += source to audio }
            object : AppAudioSubscription {
                override fun drain(onAudio: (source: Any, audio: AppAudioFrames) -> Unit) {
                    val taken = queued.toList()
                    queued.clear()
                    taken.forEach { (source, audio) -> onAudio(source, audio) }
                }

                override fun close() {
                    playerAudio = null
                }
            }
        },
        eventDispatcher = UnconfinedTestDispatcher(scheduler),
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

    private fun routeDisconnected() {
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(
                AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan,
                AVAudioSessionInterruptionReasonKey to AVAudioSessionInterruptionReasonRouteDisconnected,
            ),
        )
    }

    @Test
    fun aLostRoute_isNoInterruption_andTheGapIsReported() = runTest {
        capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink)
        capture.start()
        block(CaptureBlock(FloatArray(480), 480, 1_000_000_000L))
        port.instances.single().stop()
        control.log.clear()
        routeDisconnected()
        interruption(AVAudioSessionInterruptionTypeEnded)
        block(CaptureBlock(FloatArray(480), 480, 2_000_000_000L))

        assertTrue("activate" in control.log, control.log.toString())
        assertTrue(port.instances.single().isRunning)
        assertEquals(listOf(EngineEvent.FirstAudio, EngineEvent.Restarted(47_520)), sink.events)
        assertEquals(listOf(0L, 0L), sink.gaps)
    }

    @Test
    fun aSessionRefusedTwiceAfterALostRoute_isAnInterruption() = runTest {
        val capture = capture(manages = true, scheduler = testScheduler)
        capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink)
        capture.start()
        control.refuseActivation = 561017449L

        routeDisconnected()
        assertTrue(sink.events.isEmpty(), sink.events.toString())
        advanceUntilIdle()

        assertEquals(
            listOf(
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)),
                EngineEvent.InterruptionEnded(shouldResume = false),
            ),
            sink.events,
        )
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
    @Test
    fun aRefusedRestartAfterALostRoute_isTriedOnceMore() = runTest {
        for (refusals in listOf(1, 2)) {
            sink.events.clear()
            val capture = capture(manages = true, scheduler = testScheduler)
            capture.open(EngineOpenSpec(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)), 3), sink)
            capture.start()
            val engine = port.instances.last()
            engine.refuseStarts = refusals

            routeDisconnected()
            assertTrue(sink.events.isEmpty(), "$refusals ${sink.events}")
            advanceUntilIdle()

            assertEquals(refusals == 1, engine.isRunning, "$refusals")
            assertEquals(refusals == 2, EngineEvent.Died(null) in sink.events, "$refusals ${sink.events}")
            capture.close()
        }
    }

}
