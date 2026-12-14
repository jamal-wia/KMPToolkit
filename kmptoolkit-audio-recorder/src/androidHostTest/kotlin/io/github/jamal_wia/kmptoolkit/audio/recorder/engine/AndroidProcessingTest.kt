@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

private class FakeEffects : EffectsPort {
    var available: Set<ProcessingFeature> = ProcessingFeature.entries.toSet() - ProcessingFeature.VOICE_ISOLATION
    var uncreatable: Set<ProcessingFeature> = emptySet()

    /** The state an effect reports; by default whatever was last set, as a well-behaved platform does. */
    var reports: (ProcessingFeature, Boolean) -> Boolean? = { _, set -> set }
    val calls: MutableList<String> = mutableListOf()

    override fun isAvailable(feature: ProcessingFeature): Boolean = feature in available

    override fun create(feature: ProcessingFeature, sessionId: Int): EffectHandle? {
        if (feature in uncreatable) return null
        calls.add("create($feature,$sessionId)")
        return object : EffectHandle {
            private var set: Boolean = true
            override val enabled: Boolean? get() = reports(feature, set)

            override fun setEnabled(enabled: Boolean) {
                set = enabled
                calls.add("enable($feature,$enabled)")
            }

            override fun release() {
                calls.add("release($feature)")
            }
        }
    }
}

class AndroidProcessingTest {

    private val effects = FakeEffects()
    private var unprocessed = false
    private val processing = AndroidProcessing(effects) { unprocessed }

    @Test
    fun `the default source is unprocessed only where the device declares it`() {
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, processing.source(ProcessingRequest.Off))
        unprocessed = true
        assertEquals(MediaRecorder.AudioSource.UNPROCESSED, processing.source(ProcessingRequest.Off))
    }

    @Test
    fun `echo or noise processing uses the communication source and gain alone does not`() {
        unprocessed = true
        val echo = ProcessingRequest(echoCancellation = Toggle.On)
        val noise = ProcessingRequest(noiseSuppression = Toggle.On)
        val gain = ProcessingRequest(gainControl = Toggle.On)

        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, processing.source(echo))
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, processing.source(noise))
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, processing.source(gain))
    }

    private fun attach(request: ProcessingRequest): AttachedProcessing =
        processing.attach(5, request, processing.source(request))

    @Test
    fun `off on the unprocessed source creates no effect and reads back off`() {
        unprocessed = true

        val applied = attach(ProcessingRequest.Off).applied

        assertTrue(effects.calls.isEmpty())
        assertEquals(Applied.Off, applied.noiseSuppression)
        assertEquals(Applied.Off, applied.echoCancellation)
        assertEquals(Applied.Off, applied.gainControl)
        assertNull(applied.systemMicrophoneMode)
    }

    @Test
    fun `off on the recognition source leaves echo cancellation unknown`() {
        val applied = attach(ProcessingRequest.Off).applied

        assertTrue(effects.calls.isEmpty())
        assertEquals(Applied.Off, applied.noiseSuppression)
        assertEquals(Applied.Off, applied.gainControl)
        assertEquals(Applied.Unknown, applied.echoCancellation)
    }

    @Test
    fun `the communication source gets the features not asked for turned off but not claimed off`() {
        val attached = attach(ProcessingRequest(echoCancellation = Toggle.On))

        assertEquals(Applied.On, attached.applied.echoCancellation)
        assertEquals(Applied.Unknown, attached.applied.noiseSuppression)
        assertEquals(Applied.Unknown, attached.applied.gainControl)
        assertTrue("enable(NOISE_SUPPRESSION,false)" in effects.calls)
        attached.release()
        assertEquals(3, effects.calls.count { it.startsWith("release(") })
    }

    @Test
    fun `an effect that cannot be created or read is unknown`() {
        effects.uncreatable = setOf(ProcessingFeature.NOISE_SUPPRESSION)
        effects.reports = { feature, set -> if (feature == ProcessingFeature.GAIN_CONTROL) null else set }

        val applied = attach(ProcessingRequest.VoiceCommunicationStrict).applied

        assertEquals(Applied.Unknown, applied.noiseSuppression)
        assertEquals(Applied.Unknown, applied.gainControl)
        assertEquals(Applied.On, applied.echoCancellation)
    }

    @Test
    fun `the read back is what the platform reports, not what was asked`() {
        effects.reports = { _, _ -> false }

        assertEquals(Applied.Unknown, attach(ProcessingRequest.VoiceCommunicationStrict).applied.echoCancellation)
        // Gain control alone records from the recognition source, which cannot bring it by itself.
        assertEquals(Applied.Off, attach(ProcessingRequest(gainControl = Toggle.On)).applied.gainControl)
    }

    @Test
    fun `what the communication source may do itself is not refused without a listed effect`() {
        effects.available = emptySet()
        effects.uncreatable = ProcessingFeature.entries.toSet()

        assertNull(processing.refusal(ProcessingRequest.VoiceCommunicationStrict))
        assertNull(processing.refusal(ProcessingRequest(noiseSuppression = Toggle.On)))
        assertEquals(Support.Unknown, processing.support(ProcessingFeature.ECHO_CANCELLATION))
        assertEquals(Support.Unknown, processing.support(ProcessingFeature.NOISE_SUPPRESSION))
        assertEquals(Applied.Unknown, attach(ProcessingRequest.VoiceCommunicationStrict).applied.echoCancellation)
    }

    @Test
    fun `voice isolation and gain control the source cannot bring are refused`() {
        effects.available = setOf(ProcessingFeature.NOISE_SUPPRESSION)

        val isolation = processing.refusal(ProcessingRequest(voiceIsolation = Toggle.On))
        val gain = processing.refusal(ProcessingRequest(gainControl = Toggle.On))

        assertEquals(
            UnsupportedCode.PLATFORM_CANNOT,
            assertIs<RecorderError.UnsupportedProcessing>(isolation).reason.code,
        )
        assertEquals(ProcessingFeature.GAIN_CONTROL, assertIs<RecorderError.UnsupportedProcessing>(gain).feature)
        assertIs<Support.No>(processing.support(ProcessingFeature.VOICE_ISOLATION))
        assertEquals(Support.Supported, processing.support(ProcessingFeature.NOISE_SUPPRESSION))
    }

    @Test
    fun `effects the platform names once the record runs are reported as applied`() = runTest {
        val harness = CaptureHarness()
        harness.records.onBuild = { it.activeEffects = setOf(ProcessingFeature.NOISE_SUPPRESSION) }
        val engine = harness.engine()
        val opened = engine.open(EngineOpenSpec(request(), generation = 1), harness.sink)
        assertEquals(Applied.Off, assertIs<EngineOpenResult.Opened>(opened).processing.noiseSuppression)

        engine.start()

        val changed = harness.sink.events.map { it.second }.filterIsInstance<EngineEvent.ProcessingChanged>()
        assertEquals(listOf(Applied.On), changed.map { it.applied.noiseSuppression })
        engine.close()
    }

    @Test
    fun `the engine opens with the source processing chose and reports what is applied`() = runTest {
        val harness = CaptureHarness()
        val engine = harness.engine(processing = processing)

        val opened = assertIs<EngineOpenResult.Opened>(
            engine.open(
                EngineOpenSpec(request { this.processing = ProcessingRequest.VoiceCommunicationStrict }, 1),
                harness.sink,
            ),
        )

        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, harness.records.built.single().spec.source)
        assertEquals(Applied.On, opened.processing.noiseSuppression)
        engine.close()
        assertEquals(3, effects.calls.count { it.startsWith("release(") })
    }
}
