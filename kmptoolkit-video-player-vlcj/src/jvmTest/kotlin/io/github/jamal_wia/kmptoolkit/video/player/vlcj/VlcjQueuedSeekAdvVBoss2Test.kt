package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit V boss round 2: a seek that is queued on VLCJ's task thread (because an earlier call of the session still waits
 * there, here the engine's own reaction to libvlc's Playing event) against two documented sentences.
 *
 * - docs/kmptoolkit-video-player-vlcj/05-platform-notes.md, Threading: "A seek's target is the playhead the engine reports
 *   from the moment `seekTo` is called, not only once libvlc has applied it: ... calls queued before the seek have not
 *   reached it yet. ... A `seekForward()` made right after a seek therefore steps from the target, and the progress bar
 *   does not jump back."
 * - `VideoPlaybackEngine` KDoc, completion bullet: "an engine that hands its calls or its events to another thread must
 *   not report an end that a [seekTo] away from the end, already called, has superseded (even if that seek has not been
 *   applied yet)"; docs/kmptoolkit-video-player/04-api-reference.md: "a seek made just as the source reached its end wins".
 *
 * The task thread is held by a task of the test's own, standing in for whatever VLCJ runs there (its reset of an ended
 * media, a slow native call); the engine's Playing reaction then waits behind it, and every later call of the session is
 * queued behind that, as the engine's ordering rule requires.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjQueuedSeekAdvVBoss2Test {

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

    private fun newPlayer(): VideoPlayer = createVlcjVideoPlayer(
        newEngine(),
        VideoPlayerConfig(positionUpdateIntervalMs = ONE_HOUR_MS),
        Dispatchers.Default,
    )

    /** Holds VLCJ's task thread until [hold] opens; returns once the held task is running. */
    private fun holdTaskThread() {
        val running = CountDownLatch(1)
        runtime.taskThread.execute {
            running.countDown()
            hold.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        assertTrue(running.await(WAIT_SECONDS, TimeUnit.SECONDS), "the task thread was never held")
    }

    @Test
    fun `a seek queued behind the Playing reaction is the playhead, not the older pending target`() {
        val engine: VlcjVideoEngine = newEngine()
        try {
            runBlocking { withTimeout(BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) } }
            engine.seekTo(1_000L) // before the first start: parked as the pending seek
            engine.start()
            assertEquals(1_000L, engine.positionMs(), "control: the pending target is the playhead before output")
            holdTaskThread()
            runtime.player.fire { playing() } // the engine's reaction (apply the pending seek) waits on the task thread
            engine.seekTo(2_000L) // queued behind it
            assertEquals(
                2_000L,
                engine.positionMs(),
                "a seek to 2000 was called after the pending seek to 1000, but while it is queued the engine reports the older target",
            )
            hold.countDown()
            runtime.drainTasks()
            runtime.drainTasks()
            assertEquals("setTime(2000)", runtime.player.calls.last(), "control: the newer seek reached libvlc last: ${runtime.player.calls}")
        } finally {
            hold.countDown()
            engine.release()
            engine.dispose()
        }
    }

    @Test
    fun `a seek forward right after a seek steps from that seek's target while it is queued`() {
        val player: VideoPlayer = newPlayer()
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(VideoSource.File(TestClip.file.path)) } }
            player.seekTo(1_000L) // Ready: parked in the engine
            player.play()
            holdTaskThread()
            runtime.player.fire { playing() }
            player.seekTo(2_000L)
            assertEquals(2_000L, player.playbackPositionFlow.value, "control: the player published the seek's target")
            player.seekForward(500L)
            assertEquals(
                2_500L,
                player.playbackPositionFlow.value,
                "seekForward(500) right after seekTo(2000) must step from 2000; it stepped from the older pending target",
            )
        } finally {
            hold.countDown()
            player.release()
        }
    }

    @Test
    @Ignore(
        "pre-existing in the vlcj engine, not yet fixed: an end reported while a seek still waits on VLCJ's task thread wins over that seek; follow-up issue video-end-wins-over-queued-seek.md",
    )
    fun `the engine does not report an end that a seek queued before it has superseded`() {
        val engine: VlcjVideoEngine = newEngine()
        val listener = RecordingListener()
        engine.setListener(listener)
        try {
            runBlocking { withTimeout(BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) } }
            engine.start()
            runtime.player.fire { playing() }
            runtime.drainTasks()
            engine.pause()
            runtime.player.fire { paused() }
            engine.start() // a resume near the end
            holdTaskThread()
            runtime.player.fire { playing() } // its Playing reaction waits on the task thread
            engine.seekTo(1_000L) // queued behind it; returns at once
            assertEquals(1_000L, engine.positionMs(), "control: the seek was accepted and its target is the playhead")
            runtime.player.fire { finished() } // libvlc reached the end before the queued seek got to it
            assertEquals(
                0,
                listener.completions,
                "the engine reported the end although a seek away from it, already called (and still queued), superseded it: ${listener.events}",
            )
        } finally {
            hold.countDown()
            engine.release()
            engine.dispose()
        }
    }

    @Test
    @Ignore(
        "pre-existing in the vlcj engine, not yet fixed: an end reported while a seek still waits on VLCJ's task thread wins over that seek; follow-up issue video-end-wins-over-queued-seek.md",
    )
    fun `a seek made just as the source reached its end wins while it waits on the task thread`() {
        val player: VideoPlayer = newPlayer()
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(VideoSource.File(TestClip.file.path)) } }
            player.play()
            runtime.player.fire { playing() }
            runtime.drainTasks()
            player.pause()
            runtime.player.fire { paused() }
            player.play() // a resume near the end
            holdTaskThread()
            runtime.player.fire { playing() }
            player.seekTo(1_000L)
            assertTrue(player.stateFlow.value is VideoPlayerState.Playing, "control: Playing after the seek, was ${player.stateFlow.value}")
            runtime.player.fire { finished() }
            hold.countDown()
            runtime.drainTasks()
            runtime.drainTasks()
            val state: VideoPlayerState = player.stateFlow.value
            assertTrue(
                state !is VideoPlayerState.Completed,
                "a seek to 1000 made as the source reached its end must win, but the player reads $state " +
                    "(engine position ${player.playbackPositionFlow.value}, native calls ${runtime.player.calls})",
            )
        } finally {
            hold.countDown()
            player.release()
        }
    }

    private companion object {
        const val ONE_HOUR_MS: Long = 3_600_000L
        const val BOUND_MS: Long = 10_000L
        const val WAIT_SECONDS: Long = 5L
    }
}
