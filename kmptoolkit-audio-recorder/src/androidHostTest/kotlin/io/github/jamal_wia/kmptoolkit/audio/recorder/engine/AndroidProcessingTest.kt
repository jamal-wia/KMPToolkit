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

    @Test
    fun `off creates no effect and reads back off`() {
        val attached = processing.attach(sessionId = 5, request = ProcessingRequest.Off)

        assertTrue(effects.calls.isEmpty())
        assertEquals(Applied.Off, attached.applied.noiseSuppression)
        assertEquals(Applied.Off, attached.applied.echoCancellation)
        assertNull(attached.applied.systemMicrophoneMode)
    }

    @Test
    fun `the communication source gets the features not asked for turned off and released`() {
        val attached = processing.attach(5, ProcessingRequest(echoCancellation = Toggle.On))

        assertEquals(Applied.On, attached.applied.echoCancellation)
        assertEquals(Applied.Off, attached.applied.noiseSuppression)
        assertEquals(Applied.Off, attached.applied.gainControl)
        assertTrue("enable(NOISE_SUPPRESSION,false)" in effects.calls)
        attached.release()
        assertEquals(3, effects.calls.count { it.startsWith("release(") })
    }

    @Test
    fun `an effect that cannot be created or read is unknown`() {
        effects.uncreatable = setOf(ProcessingFeature.NOISE_SUPPRESSION)
        effects.reports = { feature, set -> if (feature == ProcessingFeature.GAIN_CONTROL) null else set }

        val applied = processing.attach(5, ProcessingRequest.VoiceCommunication).applied

        assertEquals(Applied.Unknown, applied.noiseSuppression)
        assertEquals(Applied.Unknown, applied.gainControl)
        assertEquals(Applied.On, applied.echoCancellation)
    }

    @Test
    fun `the read back is what the platform reports, not what was asked`() {
        effects.reports = { _, _ -> false }

        assertEquals(Applied.Off, processing.attach(5, ProcessingRequest.VoiceCommunication).applied.echoCancellation)
    }

    @Test
    fun `voice isolation and missing hardware are refused and reported in advance`() {
        effects.available = setOf(ProcessingFeature.NOISE_SUPPRESSION)

        val isolation = processing.refusal(ProcessingRequest(voiceIsolation = Toggle.On))
        val echo = processing.refusal(ProcessingRequest(echoCancellation = Toggle.On))

        assertEquals(
            UnsupportedCode.PLATFORM_CANNOT,
            assertIs<RecorderError.UnsupportedProcessing>(isolation).reason.code,
        )
        assertEquals(ProcessingFeature.ECHO_CANCELLATION, assertIs<RecorderError.UnsupportedProcessing>(echo).feature)
        assertNull(processing.refusal(ProcessingRequest(noiseSuppression = Toggle.On)))
        assertIs<Support.No>(processing.support(ProcessingFeature.VOICE_ISOLATION))
        assertEquals(Support.Supported, processing.support(ProcessingFeature.NOISE_SUPPRESSION))
    }

    @Test
    fun `the engine opens with the source processing chose and reports what is applied`() = runTest {
        val harness = CaptureHarness()
        val engine = harness.engine(processing = processing)

        val opened = assertIs<EngineOpenResult.Opened>(
            engine.open(
                EngineOpenSpec(request { this.processing = ProcessingRequest.VoiceCommunication }, 1),
                harness.sink,
            ),
        )

        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, harness.records.built.single().spec.source)
        assertEquals(Applied.On, opened.processing.noiseSuppression)
        engine.close()
        assertEquals(3, effects.calls.count { it.startsWith("release(") })
    }
}
