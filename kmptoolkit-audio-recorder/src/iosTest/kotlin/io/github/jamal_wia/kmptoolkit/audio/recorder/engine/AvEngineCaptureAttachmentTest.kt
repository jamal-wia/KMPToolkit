@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the capture engine promises about callbacks of an attachment that is over and about giving back what it
 * registered with the platform.
 */
class AvEngineCaptureAttachmentTest {

    private val control = Control()
    private val port = Port()
    private val platform = CaptureFake()
    private val sink = SinkFake()
    private val center = NSNotificationCenter()

    private fun engine() = AvEngineCapture(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        managesAudioSession = true,
        eventDispatcher = UnconfinedTestDispatcher(),
    )

    private val request = RecordingRequest(outputs = RecordingOutputs(files = listOf(WavOutput(path = "/tmp/a.wav"))))

    private suspend fun AvEngineCapture.startedWith(target: EngineSink, generation: Long = 7) {
        assertIs<EngineOpenResult.Opened>(open(EngineOpenSpec(request, generation), target))
        assertEquals(EngineCallResult.Success, start())
    }

    private fun interrupt(type: ULong? = AVAudioSessionInterruptionTypeBegan) {
        val info: Map<Any?, Any>? = type?.let { mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to it) }
        center.postNotificationName(AVAudioSessionInterruptionNotification, null, info)
    }

    private fun block() = CaptureBlock(FloatArray(480), 480, 1_000L)

    private val began: EngineEvent =
        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false))

    private fun assertEverythingReturned() {
        assertEquals(platform.taps, platform.removed)
        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
        assertEquals(false, port.instances.last().isRunning)
    }

    @Test
    fun interruptionWithoutAType_isNotReported() = runTest {
        engine().startedWith(sink)
        interrupt(type = null)

        assertEquals(emptyList(), sink.events)
    }

    @Test
    fun callbacksOfAClosedCapture_reachNobody() = runTest {
        val capture = engine()
        capture.startedWith(sink)
        val oldTap = platform.block
        capture.close()
        oldTap(block())
        interrupt()
        port.reset()

        assertEquals(emptyList(), sink.events)
        assertEquals(emptyList(), sink.audio)
        assertEverythingReturned()
    }

    @Test
    fun reopening_silencesTheAttachmentBefore_andReportsEachEventOnce() = runTest {
        val capture = engine()
        val first = SinkFake()
        capture.startedWith(first, generation = 1)
        val oldTap = platform.block
        capture.startedWith(sink, generation = 2)
        oldTap(block())
        interrupt()

        assertEquals(emptyList(), first.events)
        assertEquals(emptyList(), first.audio)
        assertEquals(emptyList(), sink.audio)
        assertEquals(listOf(began), sink.events)
    }

    @Test
    fun closingFromInsideADelivery_deliversThatEventOnceAndNothingAfter() = runTest {
        val capture = engine()
        val closing = object : EngineSink by sink {
            override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
                sink.onEvent(generation, track, event)
                capture.close()
            }
        }
        capture.startedWith(closing)
        interrupt()
        interrupt()

        assertEquals(listOf(began), sink.events)
        assertEverythingReturned()
    }

    @Test
    fun releasingACaptureThatNeverOpened_isSafe() {
        val capture = engine()
        capture.stop()
        capture.close()
        capture.close()

        assertEquals(emptyList(), control.log)
    }

    @Test
    fun aFailedResume_keepsNothingRegistered() = runTest {
        val capture = engine()
        capture.startedWith(sink)
        capture.pause()
        platform.broken = true

        val result = assertIs<EngineCallResult.Failure>(capture.resume())

        assertIs<RecorderError.EngineFailure>(result.error)
        assertEverythingReturned()
    }

    @Test
    fun aDeadEngine_isReportedOnceAndStillGivesEverythingBack() = runTest {
        val capture = engine()
        capture.startedWith(sink)
        port.reset()
        port.reset()
        capture.close()

        assertEquals(listOf<EngineEvent>(EngineEvent.Died(null)), sink.events)
        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
    }
}
