@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.RouteBluetooth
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
    var refuseFocus: Boolean = false
    var refuseRoute: Boolean = false
    val focus: MutableList<OtherAppsAudio> = mutableListOf()
    var wished: BuiltInOutput? = null
    var output: AudioOutputKind = AudioOutputKind.LOUDSPEAKER
    var change: (() -> Unit)? = null

    /** Runs once, after the next look at the output and before its answer. */
    var afterLook: (() -> Unit)? = null

    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable? {
        if (refuseFocus) return null
        focus.add(otherApps)
        return AutoCloseable { focus.remove(otherApps) }
    }

    override fun hasEarpiece(): Boolean = earpiece

    override fun wishBuiltIn(output: BuiltInOutput, bluetooth: RouteBluetooth): RouteWish {
        wished = output
        return object : RouteWish {
            override val refused: Boolean get() = refuseRoute

            override fun close() {
                wished = null
            }
        }
    }

    override fun output(inCommunicationMode: Boolean): AudioOutputKind {
        val seen: AudioOutputKind = output
        val after: (() -> Unit)? = afterLook
        afterLook = null
        after?.invoke()
        return seen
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
    fun `focus is held from open to stop for every value but MIX`() = runTest {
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
    fun `a report that is under way is never told after a newer one`() = runTest {
        val engine = harness.engine()
        engine.opened { playback = PlaybackPolicy() }
        engine.start()
        val change: () -> Unit = checkNotNull(playback.change)
        val later = Thread { change() }.apply { isDaemon = true }
        playback.output = AudioOutputKind.EARPIECE
        playback.afterLook = {
            // The route moves on and another thread reports it while this one holds its older look.
            playback.output = AudioOutputKind.BLUETOOTH
            later.start()
            val settled = setOf(Thread.State.WAITING, Thread.State.BLOCKED, Thread.State.TERMINATED)
            while (later.state !in settled) Thread.yield()
        }

        change()
        later.join()

        assertEquals(listOf(AudioOutputKind.EARPIECE, AudioOutputKind.BLUETOOTH), outputs())
        engine.close()
    }

    @Test
    fun `a refused focus is a refused session`() = runTest {
        playback.refuseFocus = true

        val result = harness.engine().opened { playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE) }

        assertEquals(
            RecorderError.StartRefused(StartRefusal.SESSION_REFUSED),
            assertIs<EngineOpenResult.Refused>(result).error,
        )
        assertEquals(0, harness.records.built.size)
    }

    @Test
    fun `a refused best-effort focus opens and says that other apps go on`() = runTest {
        playback.refuseFocus = true
        val engine = harness.engine()

        val opened = assertIs<EngineOpenResult.Opened>(
            engine.opened {
                playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE, otherAppsRequired = false)
            },
        )

        assertEquals(OtherAppsAudio.MIX, opened.otherApps)
        assertEquals(EngineCallResult.Success, engine.start())
        engine.close()
    }

    @Test
    fun `a pause that releases the input gives the focus back and a resume takes it again`() = runTest {
        val engine = harness.engine()
        engine.opened {
            playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE)
            pause = PauseBehavior.RELEASE_INPUT
        }
        engine.start()

        engine.pause()
        assertEquals(emptyList(), playback.focus)

        engine.resume()
        assertEquals(listOf(OtherAppsAudio.PAUSE), playback.focus)
        engine.close()
        assertEquals(emptyList(), playback.focus)
    }

    @Test
    fun `the built-in output stays wished over a pause and is given back at the end`() = runTest {
        conversation()
        for (behaviour in PauseBehavior.entries) {
            val engine = harness.engine()
            engine.opened {
                playback = PlaybackPolicy(BuiltInOutput.LOUDSPEAKER)
                pause = behaviour
            }
            engine.start()

            engine.pause()

            assertEquals(BuiltInOutput.LOUDSPEAKER, this@AndroidPlaybackPolicyTest.playback.wished, "$behaviour")
            assertEquals(0, harness.modeHeld)
            engine.stop()
            assertEquals(null, this@AndroidPlaybackPolicyTest.playback.wished, "$behaviour")
            engine.close()
        }
    }

    @Test
    fun `without a policy the loudspeaker is wished, other apps are paused and a change of output is told`() = runTest {
        conversation()
        val engine = harness.engine()
        val opened = assertIs<EngineOpenResult.Opened>(engine.opened { })
        assertEquals(AudioOutputKind.LOUDSPEAKER, opened.output)
        engine.start()

        playback.output = AudioOutputKind.EARPIECE
        playback.change?.invoke()

        assertEquals(BuiltInOutput.LOUDSPEAKER, playback.wished)
        assertEquals(listOf(OtherAppsAudio.PAUSE), playback.focus)
        assertEquals(listOf(AudioOutputKind.EARPIECE), outputs())
        engine.close()
    }

    @Test
    fun `a Bluetooth headset taken as input keeps the playback`() = runTest {
        conversation()
        val engine = harness.engine()
        engine.opened {
            selection = InputSelection.BluetoothHeadset()
            playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE)
        }

        engine.start()

        assertEquals(null, playback.wished)
        engine.close()
    }

    @Test
    fun `a refused route fails the start and leaves nothing held`() = runTest {
        conversation()
        playback.refuseRoute = true
        val engine = harness.engine()
        engine.opened { playback = PlaybackPolicy(otherApps = OtherAppsAudio.PAUSE) }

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
    fun `privacy and the attribution tag reach the microphone record`() = runTest {
        val engine = harness.engine(attributionTag = "dictation")

        engine.opened { privacySensitive = true }

        val spec: RecordSpec = harness.records.built.last().spec
        assertEquals(true, spec.privacySensitive)
        assertEquals("dictation", spec.attributionTag)
        engine.close()
    }

    @Test
    fun `privacy is refused by version`() = runTest {
        val asked = request { }
        for ((sdk, expected) in listOf(29 to false, 30 to true)) {
            harness.records.sdk = sdk
            val report = harness.engine().support(asked)
            assertEquals(expected, report.privacySensitive == Support.Supported, "API $sdk")
        }
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))
}
