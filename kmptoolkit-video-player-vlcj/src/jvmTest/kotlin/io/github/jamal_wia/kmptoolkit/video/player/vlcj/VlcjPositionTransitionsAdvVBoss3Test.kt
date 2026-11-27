package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit V boss 3: the vlcj playhead across the transitions of a seek (parked as pending, queued on VLCJ's task thread, in
 * flight, applied) after the boss-2 change that reports a seek still queued ahead of an older pending one.
 *
 * Contract: docs/kmptoolkit-video-player-vlcj/05-platform-notes.md, Threading: "A seek's target is the playhead the engine
 * reports from the moment `seekTo` is called, not only once libvlc has applied it", and "calls queued before the seek have not
 * reached it yet"; the engine's ordering rule (every call reaches libvlc after every call made before it).
 *
 * The task thread is held by a task of the test's own, standing in for whatever VLCJ runs there.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjPositionTransitionsAdvVBoss3Test {

    private val runtime: FakeVlcRuntime = FakeVlcRuntime().also {
        it.parsedInfo = VlcParsedInfo(durationMs = 3_000L, trackCount = 1, videoSize = null)
    }

    private val hold: CountDownLatch = CountDownLatch(1)

    @AfterTest
    fun tearDown() {
        hold.countDown()
        runtime.shutdown()
    }

    private fun newEngine(): VlcjVideoEngine =
        VlcjVideoEngine(vlcArgs = emptyList(), discover = { true }, createRuntime = { runtime })

    private fun holdTaskThread() {
        val running = CountDownLatch(1)
        runtime.taskThread.execute {
            running.countDown()
            hold.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        assertTrue(running.await(WAIT_SECONDS, TimeUnit.SECONDS), "the task thread was never held")
    }

    private fun setTimes(): List<String> = runtime.player.calls.filter { it.startsWith("setTime(") }

    /**
     * A pending seek, then two seeks queued behind the Playing reaction that applies it: at every step the playhead is the
     * newest seek called, and libvlc gets the three targets in call order, the newest last.
     */
    @Test
    fun `two seeks queued behind the Playing reaction each become the playhead and reach libvlc in order`() {
        val engine: VlcjVideoEngine = newEngine()
        try {
            runBlocking { withTimeout(BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) } }
            engine.seekTo(1_000L)
            engine.start()
            assertEquals(1_000L, engine.positionMs(), "control: the pending target is the playhead before output")
            holdTaskThread()
            runtime.player.fire { playing() }
            engine.seekTo(2_000L)
            assertEquals(2_000L, engine.positionMs(), "the first queued seek is not the playhead")
            engine.seekTo(2_500L)
            assertEquals(2_500L, engine.positionMs(), "the second queued seek is not the playhead")
            hold.countDown()
            runtime.drainTasks()
            runtime.drainTasks()
            runtime.drainTasks()
            assertEquals(listOf("setTime(1000)", "setTime(2000)", "setTime(2500)"), setTimes(), "libvlc got the seeks out of order")
            assertEquals(2_500L, engine.positionMs(), "after every seek ran the playhead is not the newest target")
        } finally {
            hold.countDown()
            engine.release()
            engine.dispose()
        }
    }

    /**
     * A seek made after the end is parked as the pending seek; the replay's Playing reaction waits on the task thread and a
     * newer seek is queued behind it: the newer one is the playhead while queued and after both ran, and it reaches libvlc
     * last.
     */
    @Test
    fun `a seek queued behind the replay of a completed source outranks the seek parked at the end`() {
        val engine: VlcjVideoEngine = newEngine()
        val listener = RecordingListener()
        engine.setListener(listener)
        try {
            runBlocking { withTimeout(BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) } }
            engine.start()
            runtime.player.fire { playing() }
            runtime.drainTasks()
            runtime.player.fire { finished() }
            runtime.drainTasks()
            assertEquals(1, listener.completions, "control: the end was reported")
            engine.seekTo(500L)
            assertEquals(500L, engine.positionMs(), "control: a seek after the end is the playhead")
            engine.start()
            holdTaskThread()
            runtime.player.fire { playing() }
            engine.seekTo(1_500L)
            assertEquals(1_500L, engine.positionMs(), "a seek queued behind the replay reads the seek parked at the end")
            hold.countDown()
            runtime.drainTasks()
            runtime.drainTasks()
            assertEquals("setTime(1500)", setTimes().last(), "the newer seek did not reach libvlc last: ${runtime.player.calls}")
            assertEquals(1_500L, engine.positionMs(), "after both seeks ran the playhead is not the newer target")
        } finally {
            hold.countDown()
            engine.release()
            engine.dispose()
        }
    }

    private companion object {
        const val WAIT_SECONDS: Long = 10L
        const val BOUND_MS: Long = 10_000L
    }
}
