@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakePlayback : PlaybackPort {
    var earpiece: Boolean = true
    var headset: Boolean = false
    var refuseFocus: Boolean = false
    var refuseRoute: Boolean = false
    val focus: MutableList<OtherAppsAudio> = mutableListOf()
    var routed: BuiltInOutput? = null
    var change: (() -> Unit)? = null

    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable? {
        if (refuseFocus) return null
        focus.add(otherApps)
        return AutoCloseable { focus.remove(otherApps) }
    }

    override fun hasEarpiece(): Boolean = earpiece

    override fun hasCallHeadset(): Boolean = headset

    override fun routeBuiltIn(output: BuiltInOutput): AutoCloseable? {
        if (refuseRoute) return null
        routed = output
        return AutoCloseable { routed = null }
    }

    override fun output(inCommunicationMode: Boolean): AudioOutputKind = when {
        headset -> AudioOutputKind.WIRED
        !inCommunicationMode || routed == BuiltInOutput.LOUDSPEAKER -> AudioOutputKind.SPEAKER
        else -> AudioOutputKind.EARPIECE
    }

    override fun observeOutput(onChange: () -> Unit): AutoCloseable {
        change = onChange
        return AutoCloseable { change = null }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPlaybackPolicyTest {

    private val playback = FakePlayback()
    private val harness = CaptureHarness().also { it.playback = playback }

    private fun conversation() {
        harness.processing.source = MediaRecorder.AudioSource.VOICE_COMMUNICATION
    }

    private suspend fun AudioRecordEngine.opened(build: RequestBuilder.() -> Unit): EngineOpenResult =
        open(EngineOpenSpec(request(build), generation = 1), harness.sink)

    private fun outputs(): List<AudioOutputKind> =
        harness.sink.events.map { it.second }.filterIsInstance<EngineEvent.OutputChanged>().map { it.output }

    @Test
    fun `the earpiece is offered only where playback can be routed`() = runTest {
        val engine = harness.engine()
        val asked = request { playback = PlaybackPolicy(BuiltInOutput.EARPIECE) }

        assertEquals(no(UnsupportedCode.COMBINATION_NOT_OFFERED), engine.support(asked).playback)

        conversation()
        assertEquals(Support.Supported, engine.support(asked).playback)

        this@AndroidPlaybackPolicyTest.playback.earpiece = false
        assertEquals(no(UnsupportedCode.HARDWARE_ABSENT), engine.support(asked).playback)
    }

    @Test
    fun `focus is held from open to stop for STOP and DUCK and never for MIX`() = runTest {
        for (others in OtherAppsAudio.entries) {
            val engine = harness.engine()
            engine.opened { playback = PlaybackPolicy(otherApps = others) }
            val expected: List<OtherAppsAudio> = if (others == OtherAppsAudio.MIX) emptyList() else listOf(others)
            assertEquals(expected, playback.focus)
            engine.start()
            assertEquals(expected, playback.focus)

            engine.stop()

            assertEquals(emptyList(), playback.focus)
            engine.close()
        }
    }

    @Test
    fun `a refused focus is a refused session`() = runTest {
        playback.refuseFocus = true

        val result = harness.engine().opened { playback = PlaybackPolicy() }

        assertEquals(
            RecorderError.StartRefused(StartRefusal.SESSION_REFUSED),
            assertIs<EngineOpenResult.Refused>(result).error,
        )
        assertEquals(0, harness.records.built.size)
    }

    @Test
    fun `a pause that releases the input gives the focus back and a resume takes it again`() = runTest {
        val engine = harness.engine()
        engine.opened {
            playback = PlaybackPolicy()
            pause = PauseBehavior.RELEASE_INPUT
        }
        engine.start()

        engine.pause()
        assertEquals(emptyList(), playback.focus)

        engine.resume()
        assertEquals(listOf(OtherAppsAudio.STOP), playback.focus)
        engine.close()
        assertEquals(emptyList(), playback.focus)
    }

    @Test
    fun `a conversation goes to the loudspeaker while recording and the output is told`() = runTest {
        conversation()
        val engine = harness.engine()
        val opened = assertIs<EngineOpenResult.Opened>(
            engine.opened { playback = PlaybackPolicy(BuiltInOutput.LOUDSPEAKER) },
        )
        assertEquals(AudioOutputKind.SPEAKER, opened.output)

        engine.start()

        assertEquals(BuiltInOutput.LOUDSPEAKER, playback.routed)
        engine.pause()
        assertEquals(null, playback.routed)
        engine.close()
    }

    @Test
    fun `without a policy nothing is routed and the earpiece of the call is told`() = runTest {
        conversation()
        val engine = harness.engine()
        engine.opened { }

        engine.start()

        assertEquals(null, playback.routed)
        assertEquals(listOf(AudioOutputKind.EARPIECE), outputs())
        engine.close()
    }

    @Test
    fun `a headset takes over the built-in route and gives it back when it goes`() = runTest {
        conversation()
        val engine = harness.engine()
        engine.opened { playback = PlaybackPolicy() }
        engine.start()

        playback.headset = true
        playback.change?.invoke()
        assertEquals(null, playback.routed)

        playback.headset = false
        playback.change?.invoke()
        assertEquals(BuiltInOutput.LOUDSPEAKER, playback.routed)
        assertEquals(AudioOutputKind.WIRED, outputs().first())
        assertEquals(AudioOutputKind.SPEAKER, outputs().last())
        engine.close()
    }

    @Test
    fun `a Bluetooth headset taken as input keeps the playback`() = runTest {
        conversation()
        val engine = harness.engine()
        engine.opened {
            selection = InputSelection.BluetoothHeadset()
            playback = PlaybackPolicy()
        }

        engine.start()

        assertEquals(null, playback.routed)
        engine.close()
    }

    @Test
    fun `a refused route fails the start and leaves nothing held`() = runTest {
        conversation()
        playback.refuseRoute = true
        val engine = harness.engine()
        engine.opened { playback = PlaybackPolicy() }

        val started = engine.start()

        assertEquals(
            RecorderError.StartRefused(StartRefusal.SESSION_REFUSED),
            assertIs<EngineCallResult.Failure>(started).error,
        )
        assertEquals(0, harness.modeHeld)
        assertEquals(emptyList(), playback.focus)
        engine.close()
    }

    @Test
    fun `privacy and attribution reach the microphone record`() = runTest {
        val engine = harness.engine()

        engine.opened {
            privacySensitive = true
            attributionTag = "dictation"
        }

        val spec: RecordSpec = harness.records.built.last().spec
        assertEquals(true, spec.privacySensitive)
        assertEquals("dictation", spec.attributionTag)
        engine.close()
    }

    @Test
    fun `privacy and attribution are refused by version`() = runTest {
        val asked = request { }
        for ((sdk, expected) in listOf(29 to listOf(false, false), 30 to listOf(true, false), 31 to listOf(true, true))) {
            harness.records.sdk = sdk
            val report = harness.engine().support(asked)
            val answers = listOf(report.privacySensitive, report.attribution).map { it == Support.Supported }
            assertEquals(expected, answers, "API $sdk")
        }
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))
}
