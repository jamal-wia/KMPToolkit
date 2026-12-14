@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioAttributes
import android.media.projection.MediaProjection
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturedUsage
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.deviceAudio
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

private class FakeProjections : ProjectionPort {
    var stop: (() -> Unit)? = null
    var closed: Int = 0

    override fun observeStop(projection: MediaProjection, onStop: () -> Unit): AutoCloseable {
        stop = onStop
        return AutoCloseable { closed++ }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackCaptureSourceTest {

    private val projections = FakeProjections()
    private val projection: MediaProjection = Shadow.newInstanceOf(MediaProjection::class.java)

    private fun harness(sdk: Int = 34): CaptureHarness =
        CaptureHarness(PlaybackCaptureSource(sdk, projections)).also { it.records.sdk = sdk }

    @Test
    fun `below api 29 device audio is too old`() = runTest {
        val harness = harness(sdk = 28)

        val result = harness.engine().open(
            EngineOpenSpec(request { sources = AudioSources.deviceAudio(projection) }, 1),
            harness.sink,
        )

        val error = assertIs<RecorderError.UnsupportedSource>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(UnsupportedCode.OS_VERSION_TOO_OLD, error.reason.code)
        assertEquals("29", error.reason.minimumPlatformVersion)
    }

    @Test
    fun `a scope without a projection cannot be captured`() = runTest {
        val harness = harness()

        val result = harness.engine().open(
            EngineOpenSpec(request { sources = AudioSources.deviceAudio(DeviceAudioScope.System) }, 1),
            harness.sink,
        )

        val error = assertIs<RecorderError.UnsupportedSource>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(UnsupportedCode.PLATFORM_CANNOT, error.reason.code)
    }

    @Test
    fun `device audio alone opens one playback record with the usages and ends with the projection`() = runTest {
        val harness = harness()
        val engine = harness.engine()
        val sources = AudioSources.deviceAudio(projection, setOf(CapturedUsage.GAME, CapturedUsage.MEDIA))

        val opened = assertIs<EngineOpenResult.Opened>(
            engine.open(EngineOpenSpec(request { this.sources = sources }, 1), harness.sink),
        )

        val spec = harness.records.built.single().spec
        assertNull(spec.source)
        assertEquals(listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME), spec.playback?.usages)
        assertEquals(InputKind.DEVICE_AUDIO, opened.input?.kind)
        projections.stop!!.invoke()
        assertEquals(
            listOf<Pair<Int, EngineEvent>>(0 to EngineEvent.Interrupted(InterruptionReason.ProjectionStopped)),
            harness.sink.events,
        )
        engine.close()
        assertEquals(1, projections.closed)
    }

    @Test
    fun `combined sources open two tracks, microphone first`() = runTest {
        val harness = harness()
        val engine = harness.engine()
        val sources = AudioSources.combined(
            AudioSources.microphone(),
            AudioSources.deviceAudio(projection),
            TrackLayout.Separate,
        )
        engine.open(EngineOpenSpec(request { this.sources = sources }, 1), harness.sink)

        engine.start()
        harness.records.built.forEach { record ->
            record.floatReads.add {
                it[0] = record.number.toFloat()
                1
            }
        }
        harness.loops.run()

        assertEquals(listOf(0, 1), harness.sink.blocks.map { it.track })
        assertEquals(listOf(listOf(0f), listOf(1f)), harness.sink.blocks.map { it.samples })
        engine.close()
    }

    @Test
    fun `processing on a recording without a microphone is refused and not offered`() = runTest {
        val harness = harness()
        val engine = harness.engine()
        val deviceOnly = AudioSources.deviceAudio(projection)

        val result = engine.open(
            EngineOpenSpec(
                request {
                    sources = deviceOnly
                    processing = ProcessingRequest(noiseSuppression = Toggle.On)
                },
                1,
            ),
            harness.sink,
        )
        val report = engine.support(request { sources = deviceOnly })

        assertIs<RecorderError.UnsupportedProcessing>(assertIs<EngineOpenResult.Refused>(result).error)
        assertTrue(report.processing.values.all { it is Support.No })
    }

    @Test
    fun `monitoring without a microphone is refused and not offered`() = runTest {
        val harness = harness()
        val engine = harness.engine(monitoring = { Support.Supported })
        val deviceOnly = AudioSources.deviceAudio(projection)

        val result = engine.open(
            EngineOpenSpec(
                request {
                    sources = deviceOnly
                    monitoring = Monitoring()
                },
                1,
            ),
            harness.sink,
        )

        assertIs<RecorderError.UnsupportedSource>(assertIs<EngineOpenResult.Refused>(result).error)
        assertIs<Support.No>(engine.support(request { sources = deviceOnly }).monitoring)
        assertEquals(Support.Supported, engine.support(request()).monitoring)
    }
}
