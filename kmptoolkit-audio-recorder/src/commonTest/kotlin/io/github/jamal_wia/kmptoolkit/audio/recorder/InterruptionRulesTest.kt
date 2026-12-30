@file:OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction.CONTINUE
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction.PAUSE
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction.STOP
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.CombinedInputEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class InterruptionRulesTest {

    private enum class Stage { READY, ARMED, WAITING, RECORDING, PAUSED }

    private val taken: InterruptionReason = InterruptionReason.AudioSessionInterrupted(false)

    private fun ruled(
        rules: InterruptionRules,
        preRollFrames: Int = 0,
        trigger: StartTrigger = StartTrigger.Immediate,
        silencedGrace: Duration = 400.milliseconds,
    ): RecordingRequest = request(preRollFrames = preRollFrames, trigger = trigger).let { base ->
        RecordingRequest(
            outputs = base.outputs,
            sources = base.sources,
            format = base.format,
            interruptions = rules,
            preRoll = base.preRoll,
            trigger = base.trigger,
            level = base.level,
            storage = base.storage,
            silencedGrace = silencedGrace,
        )
    }

    private suspend fun Harness.enter(stage: Stage, rules: InterruptionRules) {
        val request: RecordingRequest = when (stage) {
            Stage.ARMED -> ruled(rules, preRollFrames = 16)
            Stage.WAITING -> ruled(rules, trigger = StartTrigger.OnSound())
            else -> ruled(rules)
        }
        assertTrue(recorder.prepare(request).isSuccess)
        if (stage == Stage.WAITING || stage == Stage.RECORDING || stage == Stage.PAUSED) {
            assertTrue(recorder.start().isSuccess)
        }
        if (stage == Stage.PAUSED) assertTrue(recorder.pause().isSuccess)
        settle()
    }

    private fun Harness.stage(): Stage? = when (state) {
        is RecorderState.Ready -> Stage.READY
        is RecorderState.Armed -> Stage.ARMED
        is RecorderState.WaitingForSound -> Stage.WAITING
        is RecorderState.Recording -> Stage.RECORDING
        is RecorderState.Paused -> Stage.PAUSED
        else -> null
    }

    private suspend fun TestScope.eachCell(
        event: EngineEvent,
        rules: (InterruptionAction) -> InterruptionRules,
        reason: InterruptionReason,
    ) {
        for (stage in Stage.entries) {
            for (action in InterruptionAction.entries) {
                val cell = "$stage under $action"
                val harness = Harness(this)
                harness.enter(stage, rules(action))
                assertEquals(stage, harness.stage(), cell)
                harness.engine.event(event)
                testScheduler.advanceTimeBy(1.seconds)
                harness.settle()
                when {
                    action == STOP -> {
                        val ended = assertIs<RecorderState.Interrupted>(harness.state, cell)
                        assertEquals(reason, ended.reason, cell)
                    }

                    action == PAUSE && (stage == Stage.RECORDING || stage == Stage.WAITING) -> {
                        assertEquals(Stage.PAUSED, harness.stage(), cell)
                        assertEquals("pause", harness.engine.calls.last(), cell)
                        assertEquals(
                            listOf(reason),
                            harness.events<RecordingEvent.Interrupted>().map { it.reason },
                            cell,
                        )
                        assertTrue(harness.recorder.resume().isSuccess, cell)
                        assertEquals(stage, harness.stage(), cell)
                    }

                    else -> assertEquals(stage, harness.stage(), cell)
                }
                harness.recorder.release()
                harness.settle()
            }
        }
    }

    private val harnesses: MutableList<Harness> = mutableListOf()

    /** A harness that [end] releases, also after a failed assertion: a recorder left recording never stops polling. */
    private fun TestScope.released(): Harness = Harness(this).also(harnesses::add)

    private fun end() {
        harnesses.forEach {
            it.recorder.release()
            it.settle()
        }
        harnesses.clear()
    }

    private fun ending(block: suspend TestScope.() -> Unit): TestResult = runTest {
        try {
            block()
        } finally {
            end()
        }
    }

    @Test
    fun theShortFormMeansTheseRules() {
        val followed: AudioSources = AudioSources.microphone(InputSelection.ConnectedHeadset())
        for (interruption in InterruptionPolicy.entries) {
            for (loss in DeviceLossPolicy.entries) {
                for (sources in listOf(AudioSources.microphone(), followed)) {
                    val rules: InterruptionRules =
                        request(interruption = interruption, deviceLoss = loss, sources = sources).interruptions
                    val audio: InterruptionAction =
                        if (interruption == InterruptionPolicy.CONTINUE) CONTINUE else STOP
                    val lost: InterruptionAction =
                        if (loss == DeviceLossPolicy.STOP && sources !== followed) STOP else CONTINUE
                    assertEquals(InterruptionRules(audio, audio, lost), rules, "$interruption $loss $sources")
                }
            }
        }
        assertEquals(InterruptionRules(STOP, STOP, CONTINUE), InterruptionRules())
        assertEquals(InterruptionRules(PAUSE, PAUSE, CONTINUE), InterruptionRules(audioTaken = PAUSE))
    }

    @Test
    fun aTakenInputDoesWhatItsRuleSaysInEveryState() = runTest {
        eachCell(EngineEvent.Interrupted(taken), { InterruptionRules(audioTaken = it) }, taken)
    }

    @Test
    fun aLostInputDoesWhatItsRuleSaysInEveryState() = runTest {
        eachCell(EngineEvent.DeviceLost, { InterruptionRules(inputLost = it) }, InterruptionReason.InputDeviceLost)
    }

    @Test
    fun aPausedRecordingKeepsItsPositionsAndWaitsForTheApp() = runTest {
        val harness = Harness(this)
        harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = PAUSE))
        harness.engine.audio(1_600)
        harness.settle()

        harness.engine.event(EngineEvent.Interrupted(taken))
        harness.settle()
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))
        advanceTimeBy(60.seconds)
        runCurrent()

        assertEquals(Stage.PAUSED, harness.stage())
        assertEquals("pause", harness.engine.calls.last())
        assertEquals(listOf(false), harness.events<RecordingEvent.InterruptionEnded>().map { it.resumed })
        assertTrue(harness.recorder.resume().isSuccess)
        harness.engine.audio(1_600)
        harness.settle()
        assertTrue(harness.recorder.stop().isSuccess)
        assertEquals(3_200, harness.chunks.sumOf { it.samples.size })
        assertTrue(harness.events<RecordingEvent.AudioLost>().isEmpty())
    }

    @Test
    fun aPhoneCallTakesItsOwnRule() = runTest {
        val rules = InterruptionRules(audioTaken = STOP, phoneCall = PAUSE)
        val inCall = Harness(this)
        inCall.enter(Stage.RECORDING, rules)
        inCall.engine.event(EngineEvent.InPhoneCall(true))
        inCall.engine.event(EngineEvent.Interrupted(taken))
        inCall.settle()
        assertEquals(Stage.PAUSED, inCall.stage())
        inCall.recorder.release()

        val after = Harness(this)
        after.enter(Stage.RECORDING, rules)
        after.engine.event(EngineEvent.InPhoneCall(true))
        after.engine.event(EngineEvent.InPhoneCall(false))
        after.engine.event(EngineEvent.Interrupted(taken))
        after.settle()
        assertIs<RecorderState.Interrupted>(after.state)
        after.recorder.release()
    }

    @Test
    fun aCallThatArrivesWhileSilencedSwitchesTheRule() = runTest {
        val harness = Harness(this)
        harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = CONTINUE, phoneCall = PAUSE))
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(Stage.RECORDING, harness.stage())

        harness.engine.event(EngineEvent.InPhoneCall(true))
        advanceTimeBy(399)
        runCurrent()
        assertEquals(Stage.RECORDING, harness.stage())
        advanceTimeBy(2)
        runCurrent()

        assertEquals(Stage.PAUSED, harness.stage())
        assertEquals(
            listOf<InterruptionReason>(InterruptionReason.MicrophoneSilenced),
            harness.events<RecordingEvent.Interrupted>().map { it.reason },
        )
        harness.recorder.release()
    }

    @Test
    fun aSilencingPausesOnlyOnceItOutlastsItsGrace() = runTest {
        val rules = InterruptionRules(audioTaken = PAUSE)
        val harness = Harness(this)
        harness.enter(Stage.RECORDING, rules)
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(399)
        runCurrent()
        harness.engine.event(EngineEvent.Silenced(false))
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(Stage.RECORDING, harness.stage())

        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(401)
        runCurrent()
        assertEquals(Stage.PAUSED, harness.stage())
        harness.recorder.release()

        val patient = Harness(this)
        assertTrue(patient.recorder.prepare(ruled(rules, silencedGrace = Duration.INFINITE)).isSuccess)
        assertTrue(patient.recorder.start().isSuccess)
        patient.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(3_600.seconds)
        runCurrent()
        assertEquals(Stage.RECORDING, patient.stage())
        patient.recorder.release()
    }

    @Test
    fun aPauseOfTheAppThatComesFirstWins() = runTest {
        val harness = Harness(this)
        harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = PAUSE))
        harness.engine.event(EngineEvent.Interrupted(taken))
        assertTrue(harness.recorder.pause().isSuccess)
        harness.settle()

        assertEquals(Stage.PAUSED, harness.stage())
        assertEquals(1, harness.engine.calls.count { it == "pause" })
        harness.recorder.release()
    }

    @Test
    fun anEndOfTheAppThatComesBeforeTheSystemPauseIsNotUndone() = runTest {
        for (end in listOf("stop", "cancel", "release")) {
            val harness = Harness(this)
            harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = PAUSE))
            harness.engine.event(EngineEvent.Interrupted(taken))
            when (end) {
                "stop" -> assertTrue(harness.recorder.stop().isSuccess)
                "cancel" -> assertTrue(harness.recorder.cancel().isSuccess)
                else -> harness.recorder.release()
            }
            harness.settle()

            assertNull(harness.stage(), end)
            assertEquals(0, harness.engine.calls.count { it == "pause" }, end)
            assertNull(harness.owners.current, end)
            harness.recorder.release()
        }
    }

    @Test
    fun anEngineThatWillNotPauseEndsTheRecording() = runTest {
        val harness = Harness(this)
        harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = PAUSE))
        harness.engine.pauseFailure = RecorderError.EngineFailure(RecorderOperation.PAUSE, IllegalStateException())

        harness.engine.event(EngineEvent.Interrupted(taken))
        harness.settle()

        assertEquals(taken, assertIs<RecorderState.Interrupted>(harness.state).reason)
        harness.recorder.release()
    }

    @Test
    fun bothEnginesOfACombinedInputSeeEveryFieldThatIsNotTheirOwnToDrop() = runTest {
        val microphone = ScriptedEngine()
        val device = ScriptedEngine()
        val asked = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
            sources = AudioSources.combined(
                AudioSources.microphone(InputSelection.BuiltIn, InputStart.Immediate),
                AudioSources.deviceAudio(DeviceAudioScope.System),
                TrackLayout.Separate,
            ),
            format = CaptureFormat(sampleRate = 22_050),
            id = RecordingId("combined"),
            interruptions = InterruptionRules(audioTaken = PAUSE, phoneCall = CONTINUE, inputLost = STOP),
            pause = PauseBehavior.KEEP_INPUT,
            preRoll = 1.seconds,
            trigger = StartTrigger.OnSound(),
            level = LevelSettings(window = 40.milliseconds),
            storage = RecordingStorage(directoryPath = RECORDINGS),
            minimumFreeSpaceBytes = 123,
            silencedGrace = 3.seconds,
            preferNoSystemAlertInterruptions = true,
        )

        CombinedInputEngine(microphone, device).open(EngineOpenSpec(asked, generation = 1), NoSink)

        for (seen in listOf(microphone.openedRequest!!, device.openedRequest!!)) {
            assertEquals(asked.outputs, seen.outputs)
            assertEquals(asked.format, seen.format)
            assertEquals(asked.id, seen.id)
            assertEquals(asked.interruptions, seen.interruptions)
            assertEquals(asked.interruption, seen.interruption)
            assertEquals(asked.deviceLoss, seen.deviceLoss)
            assertEquals(asked.pause, seen.pause)
            assertEquals(asked.preRoll, seen.preRoll)
            assertEquals(asked.trigger, seen.trigger)
            assertEquals(asked.level, seen.level)
            assertEquals(asked.storage, seen.storage)
            assertEquals(asked.minimumFreeSpaceBytes, seen.minimumFreeSpaceBytes)
            assertEquals(asked.silencedGrace, seen.silencedGrace)
        }
        // The microphone alone hears this one, like the playback policy.
        assertTrue(microphone.openedRequest!!.preferNoSystemAlertInterruptions)
        assertEquals(InputStart.Immediate, microphone.openedRequest!!.sources.microphoneStart)
    }
    @Test
    fun aLostInputWithNothingToMoveToWaitsOnlyWhereThereIsSomethingToPause() = ending {
        for (stage in Stage.entries) {
            val harness: Harness = released()
            harness.enter(stage, InterruptionRules(inputLost = PAUSE))

            harness.engine.event(EngineEvent.DeviceLost)
            harness.engine.event(EngineEvent.InputGone(null))
            harness.settle()

            if (stage == Stage.READY || stage == Stage.ARMED) {
                val ended = assertIs<RecorderState.Interrupted>(harness.state, "$stage")
                assertEquals(InterruptionReason.EngineDied(null), ended.reason, "$stage")
            } else {
                assertEquals(Stage.PAUSED, harness.stage(), "$stage")
                assertTrue(harness.recorder.resume().isSuccess, "$stage")
            }
            end()
        }
    }

    @Test
    fun aRecordingPausedForALostInputIsNotEndedByTheEndOfACall() = ending {
        val rules = InterruptionRules(audioTaken = CONTINUE, inputLost = PAUSE)
        val lost: EngineEvent = EngineEvent.DeviceLost
        val call: EngineEvent = EngineEvent.Interrupted(taken)
        for (order in listOf(listOf(lost, call), listOf(call, lost))) {
            for (pausedFirst in listOf(true, false)) {
                val cell = "$order $pausedFirst"
                val harness: Harness = released()
                harness.enter(Stage.RECORDING, rules)
                order.forEach(harness.engine::event)
                if (pausedFirst) harness.settle()

                harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = false))
                harness.settle()

                assertEquals(Stage.PAUSED, harness.stage(), cell)
                assertEquals(
                    listOf(false),
                    harness.events<RecordingEvent.InterruptionEnded>().map { it.resumed },
                    cell,
                )
                end()
            }
        }
    }

    @Test
    fun aLossWhileTheAppHasPausedKeepsTheRecordingFromTheEndOfACall() = ending {
        val harness: Harness = released()
        harness.enter(Stage.PAUSED, InterruptionRules(audioTaken = CONTINUE, inputLost = PAUSE))

        harness.engine.event(EngineEvent.Interrupted(taken))
        harness.engine.event(EngineEvent.DeviceLost)
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = false))
        harness.settle()

        assertEquals(Stage.PAUSED, harness.stage())
        end()
    }

    @Test
    fun anEndThatArrivesAfterTheAppResumedSaysTheRecordingGoesOn() = ending {
        for (advice in listOf(true, false)) {
            val harness: Harness = released()
            harness.enter(Stage.RECORDING, InterruptionRules(audioTaken = PAUSE))
            harness.engine.event(EngineEvent.Interrupted(taken))
            harness.settle()
            assertTrue(harness.recorder.resume().isSuccess, "$advice")

            harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = advice))
            harness.settle()

            assertEquals(Stage.RECORDING, harness.stage(), "$advice")
            assertEquals(listOf(true), harness.events<RecordingEvent.InterruptionEnded>().map { it.resumed }, "$advice")
            assertEquals(1, harness.engine.calls.count { it == "resume" }, "$advice")
            end()
        }
    }

}
