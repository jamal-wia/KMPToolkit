package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit V boss round 2: a seek in flight when a LOOPING source reaches its end.
 *
 * docs/kmptoolkit-video-player-vlcj/05-platform-notes.md: "A seek that is in flight when the source's end is reported is
 * not lost: libvlc 3 makes `set_time` wait for the running end-of-media callback and then ignores the seek on the ended
 * input. The engine keeps the seek's target as a pending seek ..."; `VideoPlaybackEngine.seekTo`: "Moves the playhead to
 * [positionMs]"; [VideoPlaybackEngine.setLooping]: "makes the platform restart the source at its end".
 *
 * The model is the libvlc behaviour the engine's own comments cite: `set_time` waits for the running EndReached callback
 * (probes lock2.c to lock5.c) and does nothing on an ended input (probe seekend5.c); with repeat on, VLCJ's own handler,
 * registered before the engine's listener, submits the replay to the task thread when the end is raised (the engine's
 * comment on `finished`). The non-looping twin of this scenario is `VlcjSeekDuringEndR5AdversarialTest`.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjLoopWrapSeekAdvVBoss2Test {

    private val events: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vb2-events").apply { isDaemon = true } }
    private val tasks: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vb2-tasks").apply { isDaemon = true } }
    private val inSetTime = CountDownLatch(1)
    private val gate = CountDownLatch(1)
    private var callbacks: VlcPlayerCallbacks? by stateCell(null)
    private val calls: MutableList<String> = CopyOnWriteArrayList()
    private val clock: MutableStateFlow<Long> = MutableStateFlow(1_000_000_000L)

    @AfterTest
    fun tearDown() {
        gate.countDown()
        events.shutdownNow()
        tasks.shutdownNow()
    }

    /** libvlc as the engine's comments describe it, for one looping input. */
    private inner class Model : VlcNativePlayer {
        var inputEnded: Boolean by stateCell(false)

        /** Whether an input is running: from libvlc's Playing until the end (no input runs in the restart gap). */
        var running: Boolean by stateCell(false)
        var playhead: Long by stateCell(0L)
        private var repeatOn: Boolean by stateCell(false)

        override fun prepare(mrl: String, options: List<String>): Boolean = true
        override fun parse(): Boolean {
            events.execute { callbacks!!.parsed(VlcParseStatus.DONE) }
            return true
        }
        override fun parsedInfo(): VlcParsedInfo = VlcParsedInfo(durationMs = DURATION_MS, trackCount = 1, videoSize = null)
        override fun play() {
            calls += "play"
            if (inputEnded) {
                inputEnded = false
                running = false // the replay opens a new input, which runs once it reports Playing
                playhead = 0L
            }
        }
        override fun pause() {
            calls += "pause"
        }
        override fun setTime(timeMs: Long) {
            calls += "setTime($timeMs)"
            if (timeMs == TARGET_MS && gate.count != 0L) {
                inSetTime.countDown()
                gate.await(WAIT_S, TimeUnit.SECONDS) // waits for the running EndReached callback
            }
            if (running) playhead = timeMs // ignored on an ended input and in the restart gap
        }
        override fun time(): Long = playhead
        override fun setRate(rate: Float) = Unit
        override fun setVolume(percent: Int) = Unit
        override fun rate(): Float = 1f
        override fun volume(): Int = 100
        override fun setRepeat(repeat: Boolean) {
            repeatOn = repeat
        }
        override fun repeat(): Boolean = repeatOn
        override fun submit(task: () -> Unit) {
            tasks.execute(task)
        }
        override fun stopParsing() = Unit
        override fun stop() = Unit
        override fun release() = Unit
    }

    private var model: Model? by stateCell(null)

    private val runtime = object : VlcRuntime {
        override fun newPlayer(callbacks: VlcPlayerCallbacks): VlcNativePlayer {
            this@VlcjLoopWrapSeekAdvVBoss2Test.callbacks = callbacks
            return Model().also { model = it }
        }
        override fun release() = Unit
    }

    private fun onEventThread(block: () -> Unit) {
        events.submit(block).get(WAIT_S, TimeUnit.SECONDS)
    }

    private fun drainTasks() {
        tasks.submit {}.get(WAIT_S, TimeUnit.SECONDS)
    }

    @Test
    @Ignore(
        "pre-existing in the vlcj engine, not yet fixed: a seek inside libvlc as a looping source wraps is ignored on the ended input and not applied after the restart; follow-up issue video-vlcj-seek-lost-at-loop-wrap.md",
    )
    fun `a seek in flight when a looping source wraps is applied after the restart`() {
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = { runtime },
            nanoTime = { clock.value },
        )
        try {
            runBlocking { withTimeout(WAIT_S * 1_000L) { engine.load(VideoSource.File(TestClip.file.path)) } }
            engine.setLooping(true)
            engine.start()
            val native: Model = checkNotNull(model)
            onEventThread {
                native.running = true
                callbacks!!.playing()
            }
            drainTasks()
            native.playhead = DURATION_MS - 20L

            val seeker: Thread = thread(name = "vb2-seeker", isDaemon = true) { engine.seekTo(TARGET_MS) }
            assertTrue(inSetTime.await(WAIT_S, TimeUnit.SECONDS), "control: the seek never reached libvlc")
            // libvlc raises EndReached: the input has ended, VLCJ's repeat handler (registered first) submits the replay,
            // then the engine's own listener hears the end.
            onEventThread {
                native.inputEnded = true
                native.running = false
                native.submit { native.play() }
                callbacks!!.finished()
            }
            gate.countDown() // the callback has returned: set_time goes on, on the ended input
            seeker.join(WAIT_S * 1_000L)
            assertTrue(!seeker.isAlive, "control: the seeker never returned")
            drainTasks() // the replay, and the engine's own reaction to the wrap
            assertEquals(0L, native.playhead, "control: the model replayed the input from its start")
            onEventThread {
                native.running = true
                callbacks!!.playing() // the restart reports Playing
            }
            drainTasks()
            onEventThread { callbacks!!.timeChanged(native.playhead) }
            clock.update { it + HOLD_EXPIRED_NANOS }

            val lastPlay: Int = calls.lastIndexOf("play")
            val afterRestart: List<String> = calls.subList(lastPlay + 1, calls.size)
            assertTrue(
                afterRestart.contains("setTime($TARGET_MS)") || native.playhead == TARGET_MS,
                "the seek to $TARGET_MS made as the looping source wrapped was lost: libvlc ignored it on the ended input and " +
                    "nothing applied it after the restart (calls $calls, playhead ${native.playhead}, engine ${engine.positionMs()})",
            )
        } finally {
            gate.countDown()
            engine.release()
            engine.dispose()
        }
    }

    private companion object {
        const val DURATION_MS: Long = 4_000L
        const val TARGET_MS: Long = 1_000L
        const val WAIT_S: Long = 5L
        const val HOLD_EXPIRED_NANOS: Long = 600_000_000L
    }
}
