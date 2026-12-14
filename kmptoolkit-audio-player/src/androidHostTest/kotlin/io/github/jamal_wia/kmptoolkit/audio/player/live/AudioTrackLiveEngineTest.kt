@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import android.media.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val MONO: LiveAudioFormat = LiveAudioFormat(sampleRate = 8_000, channelCount = 1)
private const val BLOCK: Int = 80

private class FakeTrack : LiveTrack {
    val log: MutableList<String> = mutableListOf()
    val written: MutableList<Float> = mutableListOf()

    /** How many samples each write takes, in order; the whole block once exhausted. */
    val takes: ArrayDeque<Int> = ArrayDeque()
    var routing: (() -> Unit)? = null
    override var playbackHeadFrames: Int = 0
    override var route: LiveOutputRoute? = null

    override fun play() {
        log.add("play")
    }

    override fun pause() {
        log.add("pause")
    }

    override fun flush() {
        log.add("flush")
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
    val routes: MutableList<LiveOutputRoute> = mutableListOf()
    val failures: MutableList<LivePlaybackError> = mutableListOf()

    override fun render(destination: FloatArray, offset: Int, frames: Int): Int {
        for (i in 0 until frames) destination[offset + i] = next++.toFloat()
        return frames
    }

    override fun onRouteChanged(output: LiveOutputRoute) {
        routes.add(output)
    }

    override fun onInterrupted() = Unit

    override fun onInterruptionEnded(shouldResume: Boolean) = Unit

    override fun onFailed(error: LivePlaybackError) {
        failures.add(error)
    }
}

private class Loops : RenderLoops {
    val steps: MutableList<() -> Boolean> = mutableListOf()
    var joins: Int = 0

    override fun start(step: () -> Boolean): RenderLoop {
        steps.add(step)
        return RenderLoop { joins++ }
    }

    fun run(count: Int = 1): Boolean {
        var alive = true
        repeat(count) { alive = steps.last().invoke() }
        return alive
    }
}

class AudioTrackLiveEngineTest {

    private val track = FakeTrack()
    private val loops = Loops()
    private val source = CountingSource()
    private var modeHeld = 0
    private var trackRefused = false
    private val engine = AudioTrackLiveEngine(
        tracks = { _, _, _ -> if (trackRefused) null else track },
        loops = loops,
        communicationMode = {
            modeHeld++
            AutoCloseable { modeHeld-- }
        },
    ).also { it.setRenderSource(source) }

    private fun openAndStart(usage: LivePlaybackUsage = LivePlaybackUsage.Media) {
        engine.open(MONO, usage, volume = 1f)
        engine.start()
    }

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
        openAndStart(LivePlaybackUsage.VoiceCommunication)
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
    fun `a failed write is reported once and ends the loop`() {
        openAndStart()
        track.takes.add(-6)

        assertEquals(false, loops.run())

        assertEquals(listOf<LivePlaybackError>(LivePlaybackError.OutputUnavailable(-6)), source.failures)
    }

    @Test
    fun `a format without a track is unsupported and start without one unavailable`() {
        trackRefused = true

        val opened = engine.open(MONO, LivePlaybackUsage.VoiceCommunication, 1f)

        assertIs<LivePlaybackError.UnsupportedFormat>(assertIs<LiveResult.Failure>(opened).error)
        assertIs<LiveResult.Failure>(engine.start())
        assertEquals(0, modeHeld)
    }

    @Test
    fun `route changes are reported`() {
        openAndStart()
        track.route = routeOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

        track.routing!!.invoke()

        assertEquals(listOf(LiveOutputRoute.BLUETOOTH), source.routes)
    }
}
