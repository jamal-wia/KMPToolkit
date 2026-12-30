package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/** Transitions, ownership, system events and release. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderStateMachineTest {

    private suspend fun Harness.record(request: RecordingRequest = request()) {
        assertTrue(recorder.prepare(request).isSuccess)
        assertTrue(recorder.start().isSuccess)
        settle()
    }

    private val Harness.interrupted: RecorderState.Interrupted get() = state as RecorderState.Interrupted

    @Test
    fun illegalCallsAreRefusedAndChangeNothing() = runTest {
        val harness = Harness(this)
        val recorder = harness.recorder
        suspend fun refused(): List<String> {
            val before = harness.state
            val answers = listOf(
                "start" to recorder.start(),
                "pause" to recorder.pause(),
                "resume" to recorder.resume(),
                "stop" to recorder.stop(),
                "cancel" to recorder.cancel(),
            )
            if (harness.state != before) return listOf("changed")
            return answers.filter { it.second.errorOrNull() is RecorderError.IllegalState }.map { it.first }
        }
        assertEquals(listOf("start", "pause", "resume", "stop", "cancel"), refused())
        recorder.prepare(request())
        assertEquals(RecorderError.IllegalState(harness.state, RecorderOperation.PAUSE), recorder.pause().errorOrNull())
        assertEquals(RecorderError.IllegalState(harness.state, RecorderOperation.STOP), recorder.stop().errorOrNull())
        recorder.start()
        assertEquals(RecorderError.IllegalState(harness.state, RecorderOperation.START), recorder.start().errorOrNull())
        assertEquals(RecorderError.IllegalState(harness.state, RecorderOperation.RESUME), recorder.resume().errorOrNull())
        assertEquals(
            RecorderError.IllegalState(harness.state, RecorderOperation.PREPARE),
            recorder.prepare(request()).errorOrNull(),
        )
        recorder.stop()
        assertEquals(listOf("start", "pause", "resume", "stop", "cancel"), refused())
    }

    @Test
    fun onePersonHoldsTheMicrophoneAndEveryFailedPrepareLetsGo() = runTest {
        val owners = MicrophoneOwners()
        val first = Harness(this, owners)
        val second = Harness(this, owners)
        val request = request()
        first.recorder.prepare(request)
        assertEquals(RecorderError.MicrophoneBusy(request.id), second.recorder.prepare(request()).errorOrNull())
        assertTrue(second.engine.calls.none { it == "open" })
        first.recorder.cancel()

        val refusal = RecorderError.StartRefused(StartRefusal.BUSY)
        val failures: List<Harness.() -> Unit> = listOf(
            { engine.openRefusal = refusal },
            { sinks.refusal = refusal },
            { monitor.answer = Support.Unknown },
            { engine.startFailure = refusal },
        )
        for (inject in failures) {
            val harness = Harness(this, owners)
            harness.inject()
            val result = harness.recorder.prepare(request(monitoring = Monitoring(), preRollFrames = 16))
            assertTrue(result is RecorderResult.Failure)
            assertTrue(harness.state is RecorderState.Failed)
            assertNull(owners.current)
            assertTrue(harness.sinks.opened.all { it.finished })
            assertEquals(harness.sinks.opened.map { it.path }, harness.fileSystem.deletedPaths)
        }
        assertTrue(second.recorder.prepare(request()).isSuccess)
        second.recorder.release()
        assertNull(owners.current)
    }

    @Test
    fun anUndecidedPermissionIsAskedForWhereTheRecorderCanAsk() = runTest {
        var asked = 0
        val harness = Harness(this, requestPermission = { engine ->
            asked++
            engine.permissionState = PermissionState.GRANTED
        })
        harness.engine.permissionState = PermissionState.NOT_DETERMINED
        assertTrue(harness.recorder.prepare(request()).isSuccess)
        assertEquals(1, asked)
        harness.recorder.cancel()
        harness.engine.permissionState = PermissionState.DENIED
        assertEquals(RecorderError.PermissionDenied, harness.recorder.prepare(request()).errorOrNull())
        assertEquals(1, asked)
    }

    @Test
    fun monitoringWithoutAMicrophoneIsRefused() = runTest {
        val harness = Harness(this)
        val request = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            sources = AudioSources.deviceAudio(DeviceAudioScope.System),
            monitoring = Monitoring(),
        )

        assertEquals(
            RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)),
            harness.recorder.prepare(request).errorOrNull(),
        )
        assertTrue(harness.engine.calls.none { it == "open" })
    }

    @Test
    fun aPlaybackPolicyThePlatformCannotHonour_isRefusedByName() = runTest {
        val harness = Harness(this)
        val asked = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE),
        )

        // The report of an engine that says nothing about policies is a refusal, not silence.
        assertEquals(
            RecorderError.UnsupportedPlayback(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            harness.recorder.prepare(asked).errorOrNull(),
        )
        assertTrue(harness.engine.calls.none { it == "open" })

        // Without a wish the default is asked for, and a platform that cannot follow it is not refused.
        val unasked = RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput()))
        assertTrue(harness.recorder.prepare(unasked).isSuccess)
        harness.recorder.release()
    }

    @Test
    fun aBestEffortWishAboutOtherApps_neverRefusesPrepareAndIsReadBack() = runTest {
        val harness = Harness(this)
        fun asked(output: BuiltInOutput) = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            playback = PlaybackPolicy(output, OtherAppsAudio.PAUSE, otherAppsRequired = false),
        )
        val refusal = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        // A platform that can only mix, then an app-owned session, of which every report is a refusal.
        val mixingOnly: (PlaybackPolicy?) -> Boolean = { it == null || it.otherApps == OtherAppsAudio.MIX }
        val appOwned: (PlaybackPolicy?) -> Boolean = { false }
        for ((takes, readBack) in listOf(mixingOnly to OtherAppsAudio.MIX, appOwned to null)) {
            harness.engine.supportAnswer = { request ->
                ScriptedEngine.report(playback = if (takes(request.playback)) Support.Supported else refusal)
            }

            val prepared = harness.recorder.prepare(asked(BuiltInOutput.LOUDSPEAKER)).getOrNull()!!

            assertEquals(readBack, prepared.otherApps)
        }

        assertEquals(
            RecorderError.UnsupportedPlayback(refusal.reason),
            harness.recorder.prepare(asked(BuiltInOutput.EARPIECE)).errorOrNull(),
        )
        harness.recorder.release()
    }

    @Test
    fun withoutAPolicy_otherAppsArePausedWhereThePlatformCanAndGoOnElsewhere() = runTest {
        val harness = Harness(this)
        val unasked = RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput()))
        val refusal = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        // A platform that can pause, then one that can only mix.
        val cases: List<Pair<Boolean, OtherAppsAudio>> =
            listOf(true to OtherAppsAudio.PAUSE, false to OtherAppsAudio.MIX)
        for ((canPause, expected) in cases) {
            harness.engine.supportAnswer = { request ->
                val followed: Boolean = canPause || request.playback?.otherApps.let { it == null || it == OtherAppsAudio.MIX }
                ScriptedEngine.report(playback = if (followed) Support.Supported else refusal)
            }

            assertEquals(expected, harness.recorder.prepare(unasked).getOrNull()!!.otherApps)
        }
        harness.recorder.release()
    }

    @Test
    fun aCaptureOptionThePlatformCannotApply_isRefusedByName() = runTest {
        val harness = Harness(this)
        val asked = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            privacySensitive = true,
        )

        assertEquals(
            RecorderError.UnsupportedCaptureOption(
                CaptureOption.PRIVACY_SENSITIVE,
                Unsupported(UnsupportedCode.PLATFORM_CANNOT),
            ),
            harness.recorder.prepare(asked).errorOrNull(),
        )
        assertTrue(harness.engine.calls.none { it == "open" })
    }

    @Test
    fun theOutputOfPlayback_isToldAtPrepareAndWhenItChanges() = runTest {
        val harness = Harness(this)
        harness.engine.openedOutput = AudioOutputKind.LOUDSPEAKER

        val prepared = harness.recorder.prepare(request())

        assertEquals(AudioOutputKind.LOUDSPEAKER, prepared.getOrNull()?.output)
        harness.recorder.start()
        harness.engine.audio(480)
        harness.engine.event(EngineEvent.OutputChanged(AudioOutputKind.BLUETOOTH))
        harness.settle()
        assertEquals(
            listOf(AudioOutputKind.BLUETOOTH),
            harness.events<RecordingEvent.OutputChanged>().map { it.output },
        )
        harness.recorder.release()
    }

    @Test
    fun preChecksRefuseBeforeAnythingIsOpened() = runTest {
        val harness = Harness(this)
        harness.engine.permissionState = PermissionState.NOT_DETERMINED
        assertEquals(RecorderError.PermissionDenied, harness.recorder.prepare(request()).errorOrNull())
        harness.engine.permissionState = PermissionState.UNKNOWN
        harness.engine.supportAnswer = {
            ScriptedEngine.report(input = Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT)))
        }
        assertEquals(
            RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT)),
            harness.recorder.prepare(request()).errorOrNull(),
        )
        harness.engine.supportAnswer = null
        harness.fileSystem.freeSpace = 5
        assertEquals(
            RecorderError.InsufficientStorage(RECORDINGS, 8L * 1024 * 1024, 5),
            harness.recorder.prepare(request()).errorOrNull(),
        )
        assertTrue(harness.engine.calls.none { it == "open" })
    }

    @Test
    fun aFailedPrepareLeavesAFileThatWasThereBefore() = runTest {
        val harness = Harness(this)
        harness.fileSystem.existingPaths += "/mine/a.wav"
        harness.engine.startFailure = RecorderError.StartRefused(StartRefusal.UNKNOWN)
        harness.recorder.prepare(request(files = listOf(WavOutput(path = "/mine/a.wav")), preRollFrames = 16))
        assertEquals(emptyList(), harness.fileSystem.deletedPaths)
    }

    @Test
    fun nothingIsDeliveredAfterStop() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100)
        harness.recorder.stop()
        harness.settle()
        val chunks = harness.chunks.size
        val events = harness.events.size
        harness.engine.audio(100)
        harness.engine.event(EngineEvent.Died(1))
        harness.settle()
        assertEquals(chunks, harness.chunks.size)
        assertEquals(events, harness.events.size)
        assertTrue(harness.state is RecorderState.Completed)
    }

    @Test
    fun anInterruptionEndsTheRecordingAndKeepsTheFiles() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100)
        val reason = InterruptionReason.AudioSessionInterrupted(wasSuspended = false)
        harness.engine.event(EngineEvent.Interrupted(reason))
        harness.settle()

        assertEquals(reason, harness.interrupted.reason)
        assertEquals(100L, harness.interrupted.result.frames)
        assertEquals(listOf(reason), harness.events<RecordingEvent.Interrupted>().map { it.reason })
        assertEquals(harness.interrupted.result, harness.recorder.stop().getOrNull())
        assertTrue(harness.fileSystem.deletedPaths.isEmpty())
        harness.recorder.cancel()
        assertEquals(harness.sinks.opened.map { it.path }, harness.fileSystem.deletedPaths)
        assertEquals(RecorderState.Idle, harness.state)
    }

    @Test
    fun continueResumesAfterTheInterruptionAndReportsTheLoss() = runTest {
        val harness = Harness(this)
        harness.record(request(interruption = InterruptionPolicy.CONTINUE))
        harness.engine.audio(100)
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))
        assertTrue(harness.state is RecorderState.Recording)
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))
        harness.engine.audio(FloatArray(100), gap = 800)
        harness.settle()

        assertEquals("resume", harness.engine.calls.last())
        assertEquals(listOf(true), harness.events<RecordingEvent.InterruptionEnded>().map { it.resumed })
        assertEquals(listOf(LossCause.INTERRUPTION), harness.events<RecordingEvent.AudioLost>().map { it.cause })

        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = false))
        harness.settle()
        assertTrue(harness.state is RecorderState.Interrupted)
    }

    /**
     * The end of an interruption is reported on a platform thread that may hold the engine's locks, so the
     * engine is not resumed from inside the report.
     */
    @Test
    fun theResumeAfterAnInterruptionLeavesTheReportingCallFirst() = runTest {
        val harness = Harness(this)
        harness.record(request(interruption = InterruptionPolicy.CONTINUE))
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))

        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))

        assertEquals("start", harness.engine.calls.last())
        harness.settle()
        assertEquals("resume", harness.engine.calls.last())
        harness.recorder.release()
    }

    @Test
    fun aNewInterruptionBeforeTheResumeCancelsIt() = runTest {
        val harness = Harness(this)
        harness.record(request(interruption = InterruptionPolicy.CONTINUE))
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))
        harness.settle()

        assertEquals("start", harness.engine.calls.last())
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))
        harness.settle()
        assertEquals("resume", harness.engine.calls.last())
        harness.recorder.release()
    }

    @Test
    fun anInterruptionBeforeTheStartLeavesAnEmptyResult() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request())
        harness.engine.event(EngineEvent.Died(7))
        harness.settle()
        assertEquals(InterruptionReason.EngineDied(7), harness.interrupted.reason)
        assertTrue(harness.interrupted.result.files.isEmpty())
        assertEquals(harness.sinks.opened.map { it.path }, harness.fileSystem.deletedPaths)
    }

    @Test
    fun aDeathReportedWhilePreparingIsNotLost() = runTest {
        val harness = Harness(this)
        harness.engine.onStart = { event(EngineEvent.Died(3)) }
        assertTrue(harness.recorder.prepare(request(preRollFrames = 16)).isSuccess)
        harness.settle()
        assertEquals(InterruptionReason.EngineDied(3), harness.interrupted.reason)
        assertNull(harness.owners.current)
    }

    @Test
    fun theSilenceGraceOfTheRequestDecidesHowLongASilencingMayLast() = runTest {
        val harness = Harness(this)
        harness.record(request(silencedGrace = 3.seconds))
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(2_900.milliseconds)
        harness.settle()
        assertTrue(harness.state is RecorderState.Recording)
        advanceTimeBy(101.milliseconds)
        harness.settle()
        assertEquals(InterruptionReason.MicrophoneSilenced, harness.interrupted.reason)
    }

    @Test
    fun silenceEndsTheRecordingOnlyWhenItLasts() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(300.milliseconds)
        harness.engine.event(EngineEvent.Silenced(false))
        advanceTimeBy(300.milliseconds)
        assertTrue(harness.state is RecorderState.Recording)
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(401.milliseconds)
        harness.settle()
        assertEquals(InterruptionReason.MicrophoneSilenced, harness.interrupted.reason)
    }

    @Test
    fun aLostDeviceFollowsThePolicy() = runTest {
        val follow = Harness(this)
        follow.record()
        follow.engine.event(EngineEvent.DeviceLost)
        val input = ActualInput(null, InputKind.USB, null)
        follow.engine.event(EngineEvent.InputChanged(input))
        follow.settle()
        assertTrue(follow.state is RecorderState.Recording)
        assertEquals(input, follow.recorder.input.value)
        assertEquals(listOf(input), follow.events<RecordingEvent.InputChanged>().map { it.input })
        follow.recorder.cancel()

        val stop = Harness(this)
        stop.record(request(deviceLoss = DeviceLossPolicy.STOP))
        stop.engine.event(EngineEvent.DeviceLost)
        stop.settle()
        assertEquals(InterruptionReason.InputDeviceLost, stop.interrupted.reason)
    }

    @Test
    fun refusedPauseAndResumeAreTypedAndKeepTheState() = runTest {
        val harness = Harness(this)
        harness.record()
        val refusal = RecorderError.StartRefused(StartRefusal.BUSY)
        harness.engine.pauseFailure = refusal
        assertEquals(refusal, harness.recorder.pause().errorOrNull())
        harness.engine.audio(100)
        harness.settle()
        assertEquals(100, harness.stream.size)
        harness.engine.pauseFailure = null
        harness.recorder.pause()
        harness.engine.resumeFailure = refusal
        assertEquals(refusal, harness.recorder.resume().errorOrNull())
        assertTrue(harness.state is RecorderState.Paused)
        harness.engine.audio(100)
        harness.settle()
        assertEquals(100, harness.stream.size)
        harness.recorder.cancel()
    }

    @Test
    fun cancelDeletesTheFilesAndResets() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(150)
        assertTrue(harness.recorder.cancel().isSuccess)
        harness.settle()
        assertEquals(RecorderState.Idle, harness.state)
        assertEquals(harness.sinks.opened.map { it.path }, harness.fileSystem.deletedPaths)
        assertNull(harness.owners.current)
        assertEquals(listOf("open", "start", "stop", "close"), harness.engine.calls)
        assertEquals(1, harness.chunks.size)
    }

    @Test
    fun releaseKeepsAnActiveRecordingAndIsFinal() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(150)
        harness.recorder.release()
        harness.recorder.release()
        harness.settle()
        assertEquals(RecorderState.Released, harness.state)
        assertNull(harness.owners.current)
        assertTrue(harness.sinks.opened.single().finished)
        assertTrue(harness.fileSystem.deletedPaths.isEmpty())
        assertEquals(listOf("open", "start", "stop", "close"), harness.engine.calls)
        assertEquals(
            RecorderError.AlreadyReleased(RecorderOperation.PREPARE),
            harness.recorder.prepare(request()).errorOrNull(),
        )
    }

    @Test
    fun releaseDuringPrepareUndoesIt() = runTest {
        val harness = Harness(this)
        val hold = CompletableDeferred<Unit>()
        harness.engine.openHold = hold
        val prepare = async { harness.recorder.prepare(request()) }
        harness.settle()
        assertEquals(RecorderState.Preparing, harness.state)
        harness.recorder.release()
        hold.complete(Unit)
        assertEquals(RecorderError.AlreadyReleased(RecorderOperation.PREPARE), prepare.await().errorOrNull())
        assertEquals(RecorderState.Released, harness.state)
        assertNull(harness.owners.current)
        assertEquals(harness.sinks.opened.map { it.path }, harness.fileSystem.deletedPaths)
    }

    @Test
    fun aCancelledPrepareReturnsToIdle() = runTest {
        val harness = Harness(this)
        harness.engine.openHold = CompletableDeferred()
        val prepare = launch { harness.recorder.prepare(request()) }
        harness.settle()
        prepare.cancel()
        prepare.join()
        assertEquals(RecorderState.Idle, harness.state)
        assertNull(harness.owners.current)
    }

    @Test
    fun aCancelledStopStillCompletes() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100)
        val stop = launch { harness.recorder.stop() }
        testScheduler.runCurrent()
        stop.cancel()
        stop.join()
        harness.settle()
        assertTrue(harness.state is RecorderState.Completed)
        assertNull(harness.owners.current)
    }

    @Test
    fun audioInputsAnswerFromTheEngine() = runTest {
        val engine = ScriptedEngine()
        val inputs = DefaultAudioInputs(engine)
        assertEquals(Support.Supported, inputs.support(request()).format)
        assertEquals(emptyList(), inputs.devices.value)
        assertEquals(Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)), inputs.showSystemMicrophoneModePicker())
        inputs.release()
        assertEquals(listOf("close"), engine.calls)
    }
}
