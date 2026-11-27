package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 3, unit B: the verdict on `VlcjConsumerFacadeR15AdversarialTest > a pause and play storm ...`, which
 * failed once under Mac load at its last line, `assertEquals(1, runtime.player.calls.count { it == "release" })`
 * (line 349), right after `player.release(); runtime.drainTasks()`.
 *
 * `VlcjVideoEngine.closeSession` hands the native teardown to the engine's teardown executor ("never on the caller's
 * thread, and never on a VLC thread"), and `drainTasks()` drains only the fake libVLC task thread, not that executor.
 * So the native `release` is asynchronous by design, and the facade test reads it with no wait. This test makes the
 * teardown executor slow on purpose (queued by hand) and shows the code is right and the other test is racy: after
 * `release()` returns the player is Idle, the native release has not happened, and it happens exactly once when the
 * teardown thread runs.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjReleaseTeardownAsyncAdvB3Test {

    private val runtime: FakeVlcRuntime = FakeVlcRuntime().also {
        it.parsedInfo = VlcParsedInfo(durationMs = 3_000L, trackCount = 1, videoSize = null)
    }
    private val queued: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
    private val slowTeardown: Executor = Executor { queued.add(it) }

    @AfterTest
    fun tearDown() {
        runtime.shutdown()
    }

    @Test
    fun `the native release after a player release waits for the teardown thread and happens once`() {
        val engine = VlcjVideoEngine(vlcArgs = emptyList(), discover = { true }, createRuntime = { runtime }, teardown = slowTeardown)
        val player: VideoPlayer = createVlcjVideoPlayer(engine, VideoPlayerConfig(positionUpdateIntervalMs = 3_600_000L), Dispatchers.Default)
        runBlocking { withTimeout(BOUND_MS) { player.prepare(VideoSource.File(TestClip.file.path)) } }
        player.play()
        runtime.drainTasks()
        player.release()
        runtime.drainTasks()
        assertEquals(VideoPlayerState.Idle, player.stateFlow.value)
        assertEquals(0, runtime.player.calls.count { it == "release" }, "the native release ran on the caller's side")
        assertTrue(queued.isNotEmpty(), "control: the teardown was handed to the teardown executor")
        while (true) (queued.poll() ?: break).run()
        assertEquals(1, runtime.player.calls.count { it == "release" }, "the native release must happen exactly once")
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
