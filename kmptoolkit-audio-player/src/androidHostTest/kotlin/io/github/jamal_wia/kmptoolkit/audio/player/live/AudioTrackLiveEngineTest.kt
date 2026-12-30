@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import android.media.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val MONO: LiveAudioFormat = LiveAudioFormat(sampleRate = 8_000, channelCount = 1)
private const val BLOCK: Int = 80

/** A hang guard: it only turns a regression that would hang into a failure. */
private const val GUARD_SECONDS: Long = 60

private class FakeTrack : LiveTrack {
    val log: MutableList<String> = mutableListOf()
    val written: MutableList<Float> = mutableListOf()

    /** How many samples each write takes, in order; the whole block once exhausted. */
    val takes: ArrayDeque<Int> = ArrayDeque()
    var routing: (() -> Unit)? = null
    override var playbackHeadFrames: Int = 0
    override var route: AudioOutputKind? = null

    override fun play() {
        log.add("play")
    }

    override fun pause() {
        log.add("pause")
    }

    override fun flush() {
        log.add("flush")
    }

    val volumes: MutableList<Float> = mutableListOf()

    override fun setVolume(volume: Float) {
        volumes.add(volume)
    }

    override fun write(samples: FloatArray, offset: Int, size: Int): Int {
        val taken: Int = takes.removeFirstOrNull() ?: size
        if (taken > 0) written.addAll(samples.copyOfRange(offset, offset + taken).toList())
        return taken
    }

    override fun setRoutingListener(listener: (() -> Unit)?) {
        routing = listener
    }

    override fun release() {
        log.add("release")
    }
}

/** Hands out the numbers 1, 2, 3, ... so that lost or repeated samples show. */
private class CountingSource : LiveRenderSource {
    var next: Int = 1
    val routes: MutableList<AudioOutputKind> = mutableListOf()
    val failures: MutableList<LivePlaybackError> = mutableListOf()

    override fun render(destination: FloatArray, offset: Int, frames: Int): Int {
        for (i in 0 until frames) destination[offset + i] = next++.toFloat()
        return frames
    }

    override fun onRouteChanged(output: AudioOutputKind) {
        routes.add(output)
    }

    val interruptions: MutableList<String> = mutableListOf()

    override fun onInterrupted() {
        interruptions.add("began")
    }

    override fun onInterruptionEnded(shouldResume: Boolean) {
        interruptions.add("ended($shouldResume)")
    }

    override fun onFailed(error: LivePlaybackError) {
        failures.add(error)
    }
}

private class FakeFocus : LiveFocus {
    var refuses: Boolean = false
    val listeners: MutableList<(FocusChange) -> Unit> = mutableListOf()
    var held: Int = 0

    override fun request(
        usage: LivePlaybackUsage,
        focus: OtherAppsAudio?,
        listener: (FocusChange) -> Unit,
    ): AutoCloseable? {
        if (refuses) return null
        listeners.add(listener)
        held++
        return AutoCloseable { held-- }
    }

    fun change(change: FocusChange) = listeners.last().invoke(change)
}

private class Loops : RenderLoops {
    val steps: MutableList<() -> Boolean> = mutableListOf()
    var joins: Int = 0

    /** Whether a join can see the loop end; false as when the caller is the loop's own thread. */
    var joinable: Boolean = true

    override fun start(step: () -> Boolean): RenderLoop {
        steps.add(step)
        return RenderLoop {
            joins++
            joinable
        }
    }

    fun run(count: Int = 1): Boolean {
        var alive = true
        repeat(count) { alive = steps.last().invoke() }
        return alive
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioTrackLiveEngineTest {

    private val track = FakeTrack()
    private val loops = Loops()
    private val source = CountingSource()
    private var modeHeld = 0
    private var wished: BuiltInOutput? = null
    private var earpiece = true
    private var trackRefused = false
    private val focus = FakeFocus()
    private val engine = AudioTrackLiveEngine(
        tracks = { _, _, _ -> if (trackRefused) null else track },
        loops = loops,
        communicationMode = { output ->
            modeHeld++
            wished = output
            AutoCloseable { modeHeld-- }
        },
        hasEarpiece = { earpiece },
        audioFocus = focus,
    ).also { it.setRenderSource(source) }

    private fun openAndStart(usage: LivePlaybackUsage = LivePlaybackUsage.MEDIA) {
        engine.open(MONO, usage, volume = 1f)
        engine.start()
    }

    @Test
    fun `the built-in output is wished with the call mode`() {
        engine.setBuiltInOutput(BuiltInOutput.EARPIECE)

        openAndStart(LivePlaybackUsage.VOICE_COMMUNICATION)

        assertEquals(BuiltInOutput.EARPIECE, wished)
        engine.close()
    }

    @Test
    fun `the earpiece is refused for media and where there is none`() {
        engine.setBuiltInOutput(BuiltInOutput.EARPIECE)

        assertEquals(
            refusedOutput(UnsupportedCode.COMBINATION_NOT_OFFERED),
            engine.open(MONO, LivePlaybackUsage.MEDIA, volume = 1f),
        )
        earpiece = false
        assertEquals(
            refusedOutput(UnsupportedCode.HARDWARE_ABSENT),
            engine.open(MONO, LivePlaybackUsage.VOICE_COMMUNICATION, volume = 1f),
        )
    }

    private fun refusedOutput(code: UnsupportedCode): LiveResult<Unit> =
        LiveResult.Failure(LivePlaybackError.UnsupportedOutput(BuiltInOutput.EARPIECE, Unsupported(code)))

    @Test
    fun `the loop pulls blocks of ten milliseconds into the track`() {
        openAndStart()

        loops.run(2)

        assertEquals((1..2 * BLOCK).map { it.toFloat() }, track.written)
        assertEquals("play", track.log.single())
    }

    @Test
    fun `a block cut short by a pause is finished after it`() {
        openAndStart()
        track.takes.add(30)
        loops.run()

        engine.pause()
        engine.start()
        loops.run()

        assertEquals((1..BLOCK).map { it.toFloat() }, track.written)
        assertEquals(1, loops.joins)
    }

    @Test
    fun `flush drops the pending rest and keeps running`() {
        openAndStart()
        track.takes.add(30)
        loops.run()

        engine.flush()
        loops.run()

        assertEquals(((1..30) + (BLOCK + 1..2 * BLOCK)).map { it.toFloat() }, track.written)
        assertTrue("flush" in track.log)
        assertEquals(2, loops.steps.size)
    }

    @Test
    fun `drain waits for the play position to reach what was pulled`() = runTest {
        openAndStart()
        loops.run(2)

        val drain = launch { engine.drain() }
        advanceTimeBy(100)
        assertTrue(drain.isActive)
        track.playbackHeadFrames = 2 * BLOCK
        advanceTimeBy(20)
        runCurrent()

        assertTrue(drain.isCompleted)
    }

    @Test
    fun `close ends a drain, the loop, the track and the communication mode`() = runTest {
        openAndStart(LivePlaybackUsage.VOICE_COMMUNICATION)
        loops.run()
        val drain = launch { engine.drain() }
        runCurrent()
        assertEquals(1, modeHeld)

        engine.close()
        engine.close()
        advanceTimeBy(20)
        runCurrent()

        assertTrue(drain.isCompleted)
        assertEquals(0, modeHeld)
        assertEquals(1, track.log.count { it == "release" })
        assertEquals(1, loops.joins)
        assertEquals(false, loops.run())
    }

    @Test
    fun `the communication mode is held only while started`() {
        engine.setRenderSource(source)
        engine.open(MONO, LivePlaybackUsage.VOICE_COMMUNICATION, 1f)
        assertEquals(0, modeHeld)

        engine.start()
        assertEquals(1, modeHeld)
        engine.flush()
        assertEquals(1, modeHeld)
        engine.pause()
        assertEquals(0, modeHeld)
        engine.start()
        assertEquals(1, modeHeld)

        focus.change(FocusChange.LOST)
        assertEquals(0, modeHeld)
        focus.change(FocusChange.REGAINED)
        engine.start()
        assertEquals(1, modeHeld)
        focus.change(FocusChange.LOST_FOR_GOOD)
        assertEquals(0, modeHeld)
    }

    @Test
    fun `a request to duck lowers the volume until the focus is back and interrupts nothing`() {
        engine.setRenderSource(source)
        engine.open(MONO, LivePlaybackUsage.VOICE_COMMUNICATION, 0.5f)
        engine.start()

        focus.change(FocusChange.DUCK)
        focus.change(FocusChange.REGAINED)
        focus.change(FocusChange.DUCK)
        engine.pause()

        assertEquals(listOf(0.1f, 0.5f, 0.1f, 0.5f), track.volumes)
        assertEquals(emptyList(), source.interruptions)
    }

    @Test
    fun `a failed write is reported once and ends the loop`() {
        openAndStart()
        track.takes.add(-6)

        assertEquals(false, loops.run())

        assertEquals(listOf<LivePlaybackError>(LivePlaybackError.OutputUnavailable(-6)), source.failures)
    }

    @Test
    fun `a format without a track is unsupported and start without one unavailable`() {
        trackRefused = true

        val opened = engine.open(MONO, LivePlaybackUsage.VOICE_COMMUNICATION, 1f)

        assertIs<LivePlaybackError.UnsupportedFormat>(assertIs<LiveResult.Failure>(opened).error)
        assertIs<LiveResult.Failure>(engine.start())
        assertEquals(0, modeHeld)
    }

    @Test
    fun `route changes are reported`() {
        openAndStart()
        track.route = routeOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

        track.routing!!.invoke()

        assertEquals(listOf(AudioOutputKind.BLUETOOTH), source.routes)
    }

    @Test
    fun `a passing focus loss pauses and its end is only reported`() {
        openAndStart()

        focus.change(FocusChange.LOST)
        focus.change(FocusChange.LOST)

        assertEquals(1, loops.joins)
        assertEquals("pause", track.log.last())
        focus.change(FocusChange.REGAINED)
        assertEquals(listOf("began", "ended(true)"), source.interruptions)
        assertEquals(1, loops.steps.size)
    }

    @Test
    fun `a pause while interrupted keeps the request so that the end is heard`() {
        openAndStart()
        focus.change(FocusChange.LOST)

        engine.pause()

        assertEquals(1, focus.held)
        focus.change(FocusChange.REGAINED)
        assertEquals(listOf("began", "ended(true)"), source.interruptions)
    }

    @Test
    fun `a focus lost for good is abandoned and asked again on start`() {
        openAndStart()

        focus.change(FocusChange.LOST_FOR_GOOD)

        assertEquals(0, focus.held)
        assertEquals(listOf("began"), source.interruptions)
        engine.start()
        assertEquals(1, focus.held)
        assertEquals(2, loops.steps.size)
    }

    @Test
    fun `a refused focus refuses the start`() {
        engine.open(MONO, LivePlaybackUsage.MEDIA, 1f)
        focus.refuses = true

        val started = engine.start()

        assertIs<LivePlaybackError.SessionRefused>(assertIs<LiveResult.Failure>(started).error)
        assertTrue(loops.steps.isEmpty())
    }

    @Test
    fun `pause and close give the focus back and late changes are ignored`() {
        openAndStart()

        engine.pause()
        assertEquals(0, focus.held)
        focus.change(FocusChange.LOST)
        engine.start()
        engine.close()
        focus.change(FocusChange.LOST)

        assertEquals(0, focus.held)
        assertEquals(emptyList(), source.interruptions)
    }

    @Test
    fun `a route report that arrives after close is dropped`() {
        openAndStart()
        track.route = AudioOutputKind.LOUDSPEAKER
        val posted: () -> Unit = track.routing!!

        engine.close()
        posted()

        assertEquals(emptyList(), source.routes)
    }

    @Test
    fun `drain of an output that failed ends`() = runTest {
        openAndStart()
        loops.run()
        track.takes.add(-6)
        val drain = launch { engine.drain() }
        runCurrent()
        assertTrue(drain.isActive)

        loops.run()
        advanceTimeBy(20)
        runCurrent()

        assertTrue(drain.isCompleted)
    }

    @Test
    fun `a loop that could not be waited for is waited for once by its successor`() {
        openAndStart()
        loops.joinable = false
        engine.pause()

        engine.start()
        loops.run(2)

        assertEquals(2, loops.joins)
    }

    @Test
    fun `a failure callback may pause while another thread is closing`() {
        assertNoDeadlock { it.close() }
    }

    @Test
    fun `a failure callback may pause while a focus loss is being handled`() {
        assertNoDeadlock { focus.change(FocusChange.LOST) }
    }

    /** [other] halts the loop while the render thread is inside `onFailed`, which then pauses the engine. */
    private fun assertNoDeadlock(other: (AudioTrackLiveEngine) -> Unit) {
        val failing = CountDownLatch(1)
        val halting = CountDownLatch(1)
        val paused = CountDownLatch(1)
        lateinit var threaded: AudioTrackLiveEngine
        threaded = AudioTrackLiveEngine(
            tracks = { _, _, _ ->
                object : LiveTrack by track {
                    override fun pause() {
                        halting.countDown()
                    }
                }
            },
            loops = ThreadRenderLoops,
            communicationMode = { AutoCloseable {} },
            hasEarpiece = { true },
            audioFocus = focus,
        )
        threaded.setRenderSource(
            object : LiveRenderSource by source {
                override fun onFailed(error: LivePlaybackError) {
                    failing.countDown()
                    check(halting.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the loop was never halted" }
                    threaded.pause()
                    paused.countDown()
                }
            },
        )
        track.takes.add(-6)
        threaded.open(MONO, LivePlaybackUsage.MEDIA, volume = 1f)
        threaded.start()
        assertTrue(failing.await(GUARD_SECONDS, TimeUnit.SECONDS), "the write never failed")

        val caller = Thread { other(threaded) }.apply { isDaemon = true }
        caller.start()
        // Hang guard only: in a deadlock neither side ever gets here.
        caller.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS))

        assertEquals(false, caller.isAlive, "the halting thread and the render thread wait for each other")
        assertEquals(0L, paused.count)
    }

    @Test
    fun `an interrupted caller still waits for the render loop to end`() {
        val ended = MutableStateFlow(false)
        val seenOnReturn = MutableStateFlow<Pair<Boolean, Boolean>?>(null)
        lateinit var loop: RenderLoop
        val caller = Thread {
            Thread.currentThread().interrupt()
            loop.join()
            seenOnReturn.value = ended.value to Thread.currentThread().isInterrupted
        }.apply { isDaemon = true }
        loop = ThreadRenderLoops.start {
            // Ends only once the caller waits in join, or has given up on it.
            while (caller.state != Thread.State.WAITING && caller.state != Thread.State.TERMINATED) Thread.yield()
            ended.value = true
            false
        }

        caller.start()
        caller.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS))

        assertEquals(true to true, seenOnReturn.value, "join gave up, or lost the interrupt")
    }
}
