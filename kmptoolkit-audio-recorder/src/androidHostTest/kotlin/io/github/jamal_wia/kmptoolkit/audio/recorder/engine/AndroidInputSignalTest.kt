@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Effects that exist and cannot be created: only the choice of the source is under test here. */
private object PlainEffects : EffectsPort {
    override fun isAvailable(feature: ProcessingFeature): Boolean = feature != ProcessingFeature.VOICE_ISOLATION

    override fun create(feature: ProcessingFeature, sessionId: Int): EffectHandle? = null
}

/** The input signal over the real Android processing and engine, with a device that does or does not declare it. */
class AndroidInputSignalTest {

    private val harness = CaptureHarness()
    private val processing = AndroidProcessing(PlainEffects) { harness.records.unprocessed }

    private suspend fun open(
        engine: AudioRecordEngine,
        build: RequestBuilder.() -> Unit = {},
    ): EngineOpenResult = engine.open(EngineOpenSpec(request(build), generation = 3), harness.sink)

    private fun sourcesBuilt(): List<Int?> = harness.records.built.map { it.spec.source }

    // --- what AUTO does, and what it reports ---

    @Test
    fun `automatic takes the unprocessed source where the device declares it and reports raw`() = runTest {
        harness.records.unprocessed = true

        val opened = assertIs<EngineOpenResult.Opened>(open(harness.engine(processing)))

        assertEquals(listOf<Int?>(MediaRecorder.AudioSource.UNPROCESSED), sourcesBuilt())
        assertEquals(ActualSignal.RAW, opened.input?.signal)
    }

    @Test
    fun `automatic without a declared unprocessed source records speech and reports it`() = runTest {
        val opened = assertIs<EngineOpenResult.Opened>(open(harness.engine(processing)))

        assertEquals(listOf<Int?>(MediaRecorder.AudioSource.VOICE_RECOGNITION), sourcesBuilt())
        assertEquals(ActualSignal.SPEECH, opened.input?.signal)
    }

    @Test
    fun `automatic that falls back from an unprocessed record that cannot be built reports speech never raw`() =
        runTest {
            harness.records.unprocessed = true
            harness.records.broken = { it.source == MediaRecorder.AudioSource.UNPROCESSED }

            val opened = assertIs<EngineOpenResult.Opened>(open(harness.engine(processing)))

            assertEquals(listOf<Int?>(MediaRecorder.AudioSource.VOICE_RECOGNITION), sourcesBuilt())
            assertEquals(ActualSignal.SPEECH, opened.input?.signal)
        }

    @Test
    fun `automatic with echo cancellation records the call tuned source and reports communication`() = runTest {
        harness.records.unprocessed = true

        val opened = assertIs<EngineOpenResult.Opened>(
            open(harness.engine(processing)) { this.processing = ProcessingRequest(echoCancellation = Toggle.ON) },
        )

        assertEquals(ActualSignal.COMMUNICATION, opened.input?.signal)
    }

    // --- explicit choices ---

    @Test
    fun `an explicit raw opens the unprocessed source and nothing else`() = runTest {
        harness.records.unprocessed = true

        val opened = assertIs<EngineOpenResult.Opened>(
            open(harness.engine(processing)) { inputSignal = InputSignal.RAW },
        )

        assertEquals(listOf<Int?>(MediaRecorder.AudioSource.UNPROCESSED), sourcesBuilt())
        assertEquals(ActualSignal.RAW, opened.input?.signal)
    }

    @Test
    fun `an explicit speech opens the recognition source even where the device declares unprocessed`() = runTest {
        harness.records.unprocessed = true

        val opened = assertIs<EngineOpenResult.Opened>(
            open(harness.engine(processing)) { inputSignal = InputSignal.SPEECH },
        )

        assertEquals(listOf<Int?>(MediaRecorder.AudioSource.VOICE_RECOGNITION), sourcesBuilt())
        assertEquals(ActualSignal.SPEECH, opened.input?.signal)
    }

    @Test
    fun `an explicit default opens the plain microphone source and reports default`() = runTest {
        harness.records.unprocessed = true

        val opened = assertIs<EngineOpenResult.Opened>(
            open(harness.engine(processing)) { inputSignal = InputSignal.STANDARD },
        )

        assertEquals(listOf<Int?>(MediaRecorder.AudioSource.MIC), sourcesBuilt())
        assertEquals(ActualSignal.STANDARD, opened.input?.signal)
    }

    @Test
    fun `an explicit default with a required feature is refused like any explicit signal`() = runTest {
        val result = open(harness.engine(processing)) {
            inputSignal = InputSignal.STANDARD
            this.processing = ProcessingRequest(echoCancellation = Toggle.ON)
        }

        assertIs<RecorderError.UnsupportedProcessing>(assertIs<EngineOpenResult.Refused>(result).error)
        assertTrue(harness.records.built.isEmpty())
    }

    @Test
    fun `an explicit raw on a device that does not declare it is refused and nothing is opened`() = runTest {
        val result = open(harness.engine(processing)) { inputSignal = InputSignal.RAW }

        val error = assertIs<RecorderError.UnsupportedCaptureOption>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(CaptureOption.INPUT_SIGNAL, error.option)
        assertEquals(UnsupportedCode.HARDWARE_ABSENT, error.reason.code)
        assertTrue(harness.records.built.isEmpty())
    }

    @Test
    fun `an explicit raw whose record cannot be built is refused and never replaced by speech`() = runTest {
        harness.records.unprocessed = true
        harness.records.broken = { it.source == MediaRecorder.AudioSource.UNPROCESSED }

        val result = open(harness.engine(processing)) { inputSignal = InputSignal.RAW }

        assertEquals(
            RecorderError.UnsupportedCaptureOption(
                CaptureOption.INPUT_SIGNAL,
                Unsupported(UnsupportedCode.PLATFORM_CANNOT),
            ),
            assertIs<EngineOpenResult.Refused>(result).error,
        )
        // A record of the recognition source would have been built had it been tried.
        assertTrue(harness.records.built.isEmpty())
    }

    @Test
    fun `an explicit signal with a required feature is refused as a combination`() = runTest {
        harness.records.unprocessed = true
        val cases: List<Pair<InputSignal, ProcessingRequest>> = listOf(
            InputSignal.RAW to ProcessingRequest(echoCancellation = Toggle.ON),
            InputSignal.RAW to ProcessingRequest(noiseSuppression = Toggle.ON),
            InputSignal.RAW to ProcessingRequest(gainControl = Toggle.ON),
            InputSignal.SPEECH to ProcessingRequest(echoCancellation = Toggle.ON),
            InputSignal.SPEECH to ProcessingRequest(gainControl = Toggle.ON),
        )

        for ((signal: InputSignal, asked: ProcessingRequest) in cases) {
            val result = open(harness.engine(processing)) {
                inputSignal = signal
                this.processing = asked
            }

            val error = assertIs<RecorderError.UnsupportedProcessing>(assertIs<EngineOpenResult.Refused>(result).error)
            assertEquals(UnsupportedCode.COMBINATION_NOT_OFFERED, error.reason.code, "$signal with $asked")
        }
        assertTrue(harness.records.built.isEmpty())
    }

    @Test
    fun `an explicit signal of a request without a microphone is refused`() = runTest {
        val result = open(harness.engine(processing)) {
            sources = AudioSources.deviceAudio(DeviceAudioScope.System)
            inputSignal = InputSignal.SPEECH
        }

        val error = assertIs<RecorderError.UnsupportedCaptureOption>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(CaptureOption.INPUT_SIGNAL, error.option)
    }

    // --- the answer in advance ---

    @Test
    fun `the support report answers for raw by the declaration of the device and for speech always`() = runTest {
        val before = harness.engine(processing).support(request())
        harness.records.unprocessed = true
        val after = harness.engine(processing).support(request())

        assertEquals(Support.Supported, before.inputSignals[InputSignal.AUTO])
        assertEquals(Support.Supported, before.inputSignals[InputSignal.SPEECH])
        assertEquals(
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT)),
            before.inputSignals[InputSignal.RAW],
        )
        assertEquals(Support.Supported, after.inputSignals[InputSignal.RAW])
    }

    @Test
    fun `next to an explicit signal every feature is answered as a combination that is not offered`() = runTest {
        harness.records.unprocessed = true
        val asked = request { inputSignal = InputSignal.RAW }
        val notOffered = Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))

        val report = harness.engine(processing).support(asked)

        for (feature in listOf(
            ProcessingFeature.NOISE_SUPPRESSION,
            ProcessingFeature.ECHO_CANCELLATION,
            ProcessingFeature.GAIN_CONTROL,
        )) {
            assertEquals(notOffered, report.processing[feature], "$feature")
        }
        // Without an explicit signal the same features are not refused for the signal.
        val automatic = harness.engine(processing).support(request())
        assertTrue(automatic.processing.getValue(ProcessingFeature.NOISE_SUPPRESSION) != notOffered)
    }

    @Test
    fun `a request without a microphone is answered with no explicit signal`() = runTest {
        val report = harness.engine(processing).support(
            request { sources = AudioSources.deviceAudio(DeviceAudioScope.System) },
        )

        assertEquals(Support.Supported, report.inputSignals[InputSignal.AUTO])
        assertIs<Support.No>(report.inputSignals[InputSignal.RAW])
        assertIs<Support.No>(report.inputSignals[InputSignal.SPEECH])
    }

    // --- what is told when the input changes ---

    @Test
    fun `an input change of the route carries the signal in force`() = runTest {
        harness.records.unprocessed = true
        val engine = harness.engine(processing)
        open(engine)

        harness.routing.emit!!(EngineEvent.InputChanged(ActualInput(null, InputKind.USB, 44_100)))

        val changed = harness.sink.events.map { it.second }.filterIsInstance<EngineEvent.InputChanged>().single()
        assertEquals(ActualInput(null, InputKind.USB, 44_100, ActualSignal.RAW), changed.input)
    }

    @Test
    fun `a record rebuilt after a pause on another source tells the new signal`() = runTest {
        harness.records.unprocessed = true
        val engine = harness.engine(processing)
        val opened = assertIs<EngineOpenResult.Opened>(open(engine))
        engine.start()
        engine.pause()
        // The device now refuses to build the unprocessed record: the automatic choice falls back.
        harness.records.broken = { it.source == MediaRecorder.AudioSource.UNPROCESSED }

        engine.resume()

        assertEquals(ActualSignal.RAW, opened.input?.signal)
        val changed = harness.sink.events.map { it.second }.filterIsInstance<EngineEvent.InputChanged>()
        assertEquals(listOf(ActualSignal.SPEECH), changed.map { it.input.signal })
    }

    @Test
    fun `a record rebuilt on the same source tells nothing`() = runTest {
        harness.records.unprocessed = true
        val engine = harness.engine(processing)
        open(engine)
        engine.start()
        engine.pause()

        engine.resume()

        assertTrue(harness.sink.events.none { it.second is EngineEvent.InputChanged })
    }
}
