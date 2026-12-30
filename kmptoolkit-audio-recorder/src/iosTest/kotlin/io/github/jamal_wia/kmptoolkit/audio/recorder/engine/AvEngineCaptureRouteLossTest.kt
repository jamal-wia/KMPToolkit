@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonRouteDisconnected
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionRules
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlin.time.Duration.Companion.seconds

private const val SECOND: Long = 1_000_000_000L
private const val REFUSED: Long = 561017449L

/**
 * A headset that goes away is no interruption of a recording: the session is taken back, the engine restarted on what
 * is left, and the time without input reported as lost.
 */
class AvEngineCaptureRouteLossTest {

    private val control = Control()
    private val port = Port()
    private val mic = device("mic", InputKind.BUILT_IN)
    private val usb = device("usb", InputKind.USB)
    private val platform = CaptureFake().also {
        it.ports = listOf(mic, usb)
        it.current = usb
        // No poll of the microphone mode, which would keep virtual time busy for ever.
        it.mode = null
    }
    private val sink = SinkFake()
    private val center = NSNotificationCenter()

    private fun TestScope.engine(manages: Boolean = true) = AvEngineCapture(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        managesAudioSession = manages,
        eventDispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    private fun request(
        input: InputSelection = InputSelection.SystemDefault,
        loss: DeviceLossPolicy = DeviceLossPolicy.FOLLOW_SYSTEM,
        pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
    ) = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(WavOutput(path = "/tmp/a.wav"))),
        sources = AudioSources.microphone(input),
        deviceLoss = loss,
        pause = pause,
    )

    private suspend fun TestScope.recording(request: RecordingRequest = request()): AvEngineCapture {
        val capture = engine()
        assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request, 7), sink))
        assertEquals(EngineCallResult.Success, capture.start())
        platform.block(block(SECOND))
        sink.events.clear()
        control.log.clear()
        return capture
    }

    private fun block(time: Long) = CaptureBlock(FloatArray(480), 480, time)

    /** The headset goes: the system stops the engine and posts the interruption of iOS 17. */
    private fun disconnect() {
        unplug()
        port.instances.last().stop()
        post(AVAudioSessionInterruptionTypeBegan, AVAudioSessionInterruptionReasonRouteDisconnected)
    }

    private fun unplug() {
        platform.ports = listOf(mic)
        platform.current = mic
    }

    private fun post(type: ULong, reason: ULong? = null) {
        val info: MutableMap<Any?, Any> = mutableMapOf(AVAudioSessionInterruptionTypeKey!! to type)
        if (reason != null) info[AVAudioSessionInterruptionReasonKey] = reason
        center.postNotificationName(AVAudioSessionInterruptionNotification, null, info)
    }

    private fun routeChange() = center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

    private fun interrupted(): List<EngineEvent> = sink.events.filterIsInstance<EngineEvent.Interrupted>()

    private fun inputs(): List<String?> =
        sink.events.filterIsInstance<EngineEvent.InputChanged>().map { it.input.device?.id?.value }

    private fun lost(): Int = sink.events.count { it == EngineEvent.DeviceLost }

    private val running: Boolean get() = port.instances.last().isRunning

    @Test
    fun theRecordingGoesOnFromWhatIsLeft_andTheGapIsReported() = runTest {
        recording()

        disconnect()
        platform.block(block(2 * SECOND))

        assertEquals(emptyList(), interrupted())
        assertEquals(0, lost())
        assertTrue("activate" in control.log, control.log.toString())
        assertTrue(running)
        assertEquals(listOf<String?>("mic"), inputs())
        assertEquals(listOf(EngineEvent.Restarted(47_520)), sink.events.filterIsInstance<EngineEvent.Restarted>())
        assertEquals(listOf(0L, 0L), sink.gaps)
    }

    @Test
    fun anEndOfADisconnection_isNotReported_butTheEndOfALaterCallIs() = runTest {
        recording()

        disconnect()
        post(AVAudioSessionInterruptionTypeEnded)
        assertTrue(sink.events.none { it is EngineEvent.InterruptionEnded }, sink.events.toString())

        post(AVAudioSessionInterruptionTypeBegan)
        post(AVAudioSessionInterruptionTypeEnded)

        assertEquals(1, interrupted().size)
        assertEquals(1, sink.events.count { it is EngineEvent.InterruptionEnded })
    }

    @Test
    fun aPinnedDeviceThatWentWithTheRoute_isADeviceLoss() = runTest {
        for (loss in DeviceLossPolicy.entries) {
            platform.ports = listOf(mic, usb)
            platform.current = usb
            sink.events.clear()
            val capture = recording(request(InputSelection.Device(AudioDeviceId("usb")), loss))

            disconnect()
            routeChange()
            advanceUntilIdle()

            assertEquals(1, lost(), "$loss")
            assertEquals(emptyList(), interrupted(), "$loss")
            // A recording that ends with the loss gets no input back.
            assertEquals(loss == DeviceLossPolicy.FOLLOW_SYSTEM, running, "$loss")
            capture.close()
        }
    }

    @Test
    fun aRouteChangeThatCameFirst_tellsTheLossOnce() = runTest {
        recording(request(InputSelection.Device(AudioDeviceId("usb"))))

        unplug()
        routeChange()
        disconnect()

        assertEquals(1, lost())
        assertEquals(listOf<String?>("mic"), inputs())
        assertEquals(emptyList(), interrupted())
        assertTrue(running)
    }

    @Test
    fun aFollowedHeadsetThatWent_movesThePreferenceToThePhone() = runTest {
        recording(request(InputSelection.ConnectedHeadset(), DeviceLossPolicy.STOP))

        disconnect()

        assertEquals("prefer mic", control.log.last { it.startsWith("prefer ") })
        assertEquals(0, lost())
        assertEquals(emptyList(), interrupted())
        assertTrue(running)
    }

    @Test
    fun aRefusedReactivation_isTriedOnceMore() = runTest {
        recording()
        control.refuseActivation = REFUSED

        disconnect()
        assertEquals(emptyList(), interrupted())
        assertTrue(!running)
        control.refuseActivation = null
        advanceUntilIdle()

        assertEquals(emptyList(), interrupted())
        assertTrue(running)
    }

    @Test
    fun aReactivationRefusedTwice_isAnInterruption_thatResumeRecoversFrom() = runTest {
        val capture = recording()
        control.refuseActivation = REFUSED

        disconnect()
        // The system reports the configuration change too: it must not end the recording meanwhile.
        port.instances.last().refuseStarts = 1
        port.changed()
        advanceUntilIdle()

        assertEquals(
            listOf<EngineEvent>(
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false)),
            ),
            interrupted(),
        )
        assertTrue(sink.events.none { it is EngineEvent.Died }, sink.events.toString())
        // Nothing else would say it is over: a rule that goes on by itself ends the recording on this.
        assertEquals(listOf(false), sink.events.filterIsInstance<EngineEvent.InterruptionEnded>().map { it.shouldResume })
        control.refuseActivation = null
        port.instances.last().refuseStarts = 0
        assertEquals(EngineCallResult.Success, capture.resume())
        assertTrue(running)
    }

    @Test
    fun aCallAtTheSameMoment_isReportedOnceAsItself() = runTest {
        recording()
        control.refuseActivation = REFUSED

        disconnect()
        post(AVAudioSessionInterruptionTypeBegan)
        advanceUntilIdle()

        assertEquals(1, interrupted().size)
        post(AVAudioSessionInterruptionTypeEnded)
        assertEquals(1, sink.events.count { it is EngineEvent.InterruptionEnded })
    }

    @Test
    fun aPauseThatKeptTheInput_resumesOnWhatIsLeft() = runTest {
        for (refusedFirst in listOf(false, true)) {
            platform.ports = listOf(mic, usb)
            platform.current = usb
            val capture = recording(request(pause = PauseBehavior.KEEP_INPUT))
            capture.pause()
            if (refusedFirst) control.refuseActivation = REFUSED

            disconnect()
            control.refuseActivation = null
            // Resumed before the second attempt is due.
            runCurrent()
            assertEquals(EngineCallResult.Success, capture.resume())
            sink.audio.clear()
            platform.block(block(9 * SECOND))
            advanceUntilIdle()

            assertTrue(running, "$refusedFirst")
            assertEquals(1, sink.audio.size, "$refusedFirst")
            assertEquals(emptyList(), interrupted(), "$refusedFirst")
            capture.close()
        }
    }

    @Test
    fun aPauseThatReleasedTheInput_takesNothingBack() = runTest {
        val capture = recording()
        capture.pause()
        control.log.clear()

        disconnect()
        advanceUntilIdle()

        assertTrue("activate" !in control.log, control.log.toString())
        assertEquals(emptyList(), interrupted())
    }

    @Test
    fun aDisconnectionBeforeTheStart_leavesARecordingThatCanStart() = runTest {
        val capture = engine()
        assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(), 7), sink))

        disconnect()

        assertEquals(emptyList(), interrupted())
        assertEquals(EngineCallResult.Success, capture.start())
        assertTrue(running)
    }

    @Test
    fun closingWhileTheSecondAttemptIsAwaited_takesNothingBack() = runTest {
        val capture = recording()
        control.refuseActivation = REFUSED
        disconnect()

        capture.close()
        control.refuseActivation = null
        control.log.clear()
        advanceUntilIdle()

        assertEquals(emptyList(), control.log)
        assertEquals(emptyList(), interrupted())
    }

    @Test
    fun aSessionOfTheApp_isReportedAsAnInterruption() = runTest {
        val capture = engine(manages = false)
        assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request(), 7), sink))
        capture.start()

        disconnect()

        assertEquals(1, interrupted().size)
        assertEquals(emptyList(), control.log)
    }

    private val buds = device("buds", InputKind.BLUETOOTH_SCO)

    private fun ruled(input: InputSelection, rules: InterruptionRules, start: InputStart? = null) = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(WavOutput(path = "/tmp/a.wav"))),
        sources = if (start == null) AudioSources.microphone(input) else AudioSources.microphone(input, start),
        interruptions = rules,
    )

    private val followedAndOthers: List<InputSelection> = listOf(
        InputSelection.SystemDefault,
        InputSelection.Device(AudioDeviceId("usb")),
        InputSelection.ConnectedHeadset(),
    )

    @Test
    fun aLostInputIsToldOnce_whicheverComesFirstAndHoweverItWasChosen() = runTest {
        for (input in followedAndOthers) {
            for (action in listOf(InterruptionAction.PAUSE, InterruptionAction.STOP)) {
                for (routeChangeFirst in listOf(true, false)) {
                    val cell = "$input $action $routeChangeFirst"
                    platform.ports = listOf(mic, usb)
                    platform.current = usb
                    val capture = recording(ruled(input, InterruptionRules(inputLost = action)))

                    unplug()
                    if (routeChangeFirst) routeChange()
                    disconnect()
                    if (!routeChangeFirst) routeChange()
                    advanceUntilIdle()

                    assertEquals(1, lost(), cell)
                    assertEquals(emptyList(), interrupted(), cell)
                    capture.close()
                }
            }
        }
    }

    @Test
    fun aLostInputThatIsWorkedAround_isNoLossForTheRecorder() = runTest {
        for (input in followedAndOthers) {
            platform.ports = listOf(mic, usb)
            platform.current = usb
            val capture = recording(ruled(input, InterruptionRules()))

            disconnect()
            routeChange()
            advanceUntilIdle()

            assertEquals(if (input is InputSelection.Device) 1 else 0, lost(), "$input")
            assertEquals(emptyList(), interrupted(), "$input")
            assertTrue(running, "$input")
            capture.close()
        }
    }

    @Test
    fun aDeviceThatOnlyPlayed_leavesTheRecordingWhereItIs() = runTest {
        recording(ruled(InputSelection.SystemDefault, InterruptionRules(inputLost = InterruptionAction.PAUSE)))

        port.instances.last().stop()
        post(AVAudioSessionInterruptionTypeBegan, AVAudioSessionInterruptionReasonRouteDisconnected)
        advanceUntilIdle()

        assertEquals(0, lost())
        assertEquals(emptyList(), interrupted())
        assertTrue(running)
    }

    @Test
    fun aWaitForALinkEndsWithTheRouteThatHasIt() = runTest {
        platform.ports = listOf(mic, buds)
        platform.current = mic
        val capture = engine()
        val start = InputStart.WaitOrFail(10.seconds)
        val opening = async {
            capture.open(EngineOpenSpec(ruled(InputSelection.ConnectedHeadset(), InterruptionRules(), start), 7), sink)
        }
        advanceTimeBy(3.seconds)
        runCurrent()
        assertTrue(!opening.isCompleted)

        platform.current = buds
        routeChange()
        runCurrent()

        assertIs<EngineOpenResult.Opened>(opening.await())
        assertEquals(3_000, currentTime)
        capture.close()
    }

    @Test
    fun aWaitThatRunsOut_fallsBackOrFailsAsTheStartSays() = runTest {
        platform.ports = listOf(mic, buds)
        platform.current = mic
        val before: Long = currentTime
        val patient = engine()
        val fallBack = ruled(InputSelection.ConnectedHeadset(), InterruptionRules(), InputStart.WaitOrFallBack(2.seconds))
        assertIs<EngineOpenResult.Opened>(patient.open(EngineOpenSpec(fallBack, 7), sink))
        assertEquals(2_000, currentTime - before)
        patient.close()

        control.log.clear()
        val strict = engine()
        val fail = ruled(InputSelection.ConnectedHeadset(), InterruptionRules(), InputStart.WaitOrFail(2.seconds))
        assertIs<EngineOpenResult.Refused>(strict.open(EngineOpenSpec(fail, 8), sink))
        assertEquals("deactivate", control.log.last(), control.log.toString())
    }

    @Test
    fun aPortTheSessionWillNotPrefer_isNotWaitedFor() = runTest {
        platform.ports = listOf(mic, buds)
        platform.current = mic
        control.onPrefer = {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.PREFERRED_INPUT, "NSOSStatus", 1L, "no")
        }
        val capture = engine()
        val start = InputStart.WaitOrFallBack(30.seconds)

        val opened = capture.open(
            EngineOpenSpec(ruled(InputSelection.ConnectedHeadset(), InterruptionRules(), start), 7),
            sink,
        )

        assertIs<EngineOpenResult.Opened>(opened)
        assertEquals(0, currentTime)
        capture.close()
    }
    @Test
    fun aLossBeforeTheRecorderStarts_underAPausingRule_leavesTheInputRunning() = runTest {
        for (input in followedAndOthers) {
            platform.ports = listOf(mic, usb)
            platform.current = usb
            val capture = engine()
            val request = ruled(input, InterruptionRules(inputLost = InterruptionAction.PAUSE))
            assertIs<EngineOpenResult.Opened>(capture.open(EngineOpenSpec(request, 7), sink))
            // A pre-roll or a trigger starts the input at prepare; the recorder's start does not reach the engine.
            assertEquals(EngineCallResult.Success, capture.start())

            disconnect()
            advanceUntilIdle()
            sink.audio.clear()
            platform.block(block(2 * SECOND))

            assertTrue(running, "$input")
            assertEquals(1, sink.audio.size, "$input")
            capture.close()
        }
    }

    /** A releasing pause restores the app's category, under which the system lists no headset. */
    private fun categoryRestored() {
        platform.ports = listOf(mic)
        platform.current = mic
        routeChange()
    }

    @Test
    fun aPauseThatReleasedTheInput_isNotTakenForALostHeadset() = runTest {
        for (input in followedAndOthers) {
            for (action in listOf(InterruptionAction.STOP, InterruptionAction.PAUSE)) {
                val cell = "$input $action"
                platform.ports = listOf(mic, usb)
                platform.current = usb
                val capture = recording(ruled(input, InterruptionRules(inputLost = action)))
                capture.pause()

                categoryRestored()
                platform.ports = listOf(mic, usb)
                platform.current = usb
                assertEquals(EngineCallResult.Success, capture.resume(), cell)
                routeChange()

                assertEquals(0, lost(), cell)
                assertEquals(emptyList(), inputs(), cell)
                capture.close()
            }
        }
    }

    @Test
    fun aHeadsetThatLeftDuringAReleasedPause_isFoundOnResume() = runTest {
        for (input in followedAndOthers) {
            for (action in InterruptionAction.entries) {
                val cell = "$input $action"
                platform.ports = listOf(mic, usb)
                platform.current = usb
                val capture = recording(ruled(input, InterruptionRules(inputLost = action)))
                capture.pause()

                unplug()
                routeChange()
                assertEquals(0, lost(), cell)
                assertEquals(EngineCallResult.Success, capture.resume(), cell)
                routeChange()

                assertEquals(if (action == InterruptionAction.STOP) 1 else 0, lost(), cell)
                assertEquals(listOf<String?>("mic"), inputs(), cell)
                assertTrue(running, cell)
                capture.close()
            }
        }
    }

    @Test
    fun aChosenDeviceLostWhileRecording_isNotAskedForByAResume() = runTest {
        val capture = recording(
            ruled(InputSelection.Device(AudioDeviceId("usb")), InterruptionRules(inputLost = InterruptionAction.PAUSE)),
        )
        disconnect()
        capture.pause()

        assertEquals(EngineCallResult.Success, capture.resume())
        assertTrue(running)
    }

    @Test
    fun aStrictWaitForAChosenBluetoothDevice_failsWithoutItsLink() = runTest {
        for (linkUp in listOf(false, true)) {
            platform.ports = listOf(mic, buds)
            platform.current = mic
            val capture = engine()
            val request =
                ruled(InputSelection.Device(AudioDeviceId("buds")), InterruptionRules(), InputStart.WaitOrFail(2.seconds))
            val opening = async { capture.open(EngineOpenSpec(request, 7), sink) }
            runCurrent()
            if (linkUp) {
                platform.current = buds
                routeChange()
            }
            advanceTimeBy(3.seconds)

            val result = opening.await()
            assertEquals(linkUp, result is EngineOpenResult.Opened, "$linkUp $result")
            capture.close()
        }
    }

}

