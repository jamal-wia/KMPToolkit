package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 10 (hostile platform, concurrency storm): the edges around an end that a seek superseded.
 * Contract sources: PlaybackEngine "an engine that hands its calls or its events to another thread must not report an
 * end that a seekTo away from the end, already called, has superseded", "unless the seek lands on the end", "Never call
 * the listener after release returns", "Transport and settings calls tolerate the wrong state and do not throw", "The
 * platform's own teardown ... finish afterwards on a thread the engine owns, exactly once".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA10ShadowMediaPlayer::class])
class MediaPlayerEngineSupersededEndStormAdvA10Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val completions: AtomicInteger = AtomicInteger()
        val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
        override fun onCompleted() { completions.incrementAndGet() }
        override fun onFailed(cause: Throwable) { failures += cause }
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private class Loaded(val engine: MediaPlayerEngine, val recorder: Recorder, val player: MediaPlayer) {
        val shadow: AdvA10ShadowMediaPlayer get() = advA10Shadow(player)
    }

    @Before
    fun setUp() {
        AdvA10ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        AdvA10ShadowMediaPlayer.reset()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun loaded(): Loaded {
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        val loading = CoroutineScope(Dispatchers.Default).async { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("load", bound = 10.seconds) { loading.isCompleted }
        loading.await()
        return Loaded(engine, recorder, assertNotNull(engine.livePlayer))
    }

    private suspend fun finish(l: Loaded) {
        AdvA10ShadowMediaPlayer.reset()
        l.engine.release()
        letQueuedFreesRun(l.engine)
        assertEquals(1, l.shadow.releases.get(), "freed exactly once")
    }

    @Test
    fun `of many seeks made while an end is queued the latest decides whether it is reported`(): Unit = runBlocking {
        val seed = 100_001L
        val random = Random(seed)
        var reported = 0
        var dropped = 0
        repeat(60) { round: Int ->
            val l: Loaded = loaded()
            l.engine.start()
            advA10NativeEnd(l.player)
            var last = 0L
            repeat(1 + random.nextInt(6)) {
                last = when (random.nextInt(5)) {
                    0 -> -random.nextLong(1_000L)
                    1 -> DURATION_MS.toLong()
                    2 -> DURATION_MS + random.nextLong(Long.MAX_VALUE / 2L)
                    3 -> DURATION_MS - 1L
                    else -> random.nextLong(DURATION_MS.toLong())
                }
                l.engine.seekTo(last)
            }
            idle()
            val expected: Int = if (last >= DURATION_MS) 1 else 0
            assertEquals(expected, l.recorder.completions.get(), "seed $seed round $round last target $last")
            if (expected == 1) reported++ else dropped++
            finish(l)
        }
        assertTrue(reported > 0 && dropped > 0, "control: both outcomes occurred ($reported, $dropped), seed $seed")
    }

    @Test
    fun `looping switched on while a superseded end is queued keeps the source playing`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.setLooping(true)
        l.engine.seekTo(1_000L)
        idle()
        assertEquals(0, l.recorder.completions.get())
        assertTrue(l.shadow.playingNow)
        assertTrue(l.player.isLooping)
        finish(l)
    }

    @Test
    fun `a pause from another thread made while the engine restarts after a dropped end wins`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.seekTo(1_000L)
        val pauses = AtomicInteger()
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "start" && pauses.compareAndSet(0, 1)) {
                val other: Thread = thread { l.engine.pause() }
                other.join(10_000L)
                check(!other.isAlive) { "pause waited for the restart" }
            }
        }
        idle()
        assertEquals(1, pauses.get(), "control: the pause landed inside the restart")
        assertFalse(l.shadow.playingNow, "the paused source was left playing")
        assertEquals(0, l.recorder.completions.get())
        finish(l)
    }

    @Test
    fun `a release made from inside the restart after a dropped end frees the handle once`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.seekTo(1_000L)
        val releases = AtomicInteger()
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "start" && releases.compareAndSet(0, 1)) l.engine.release()
        }
        idle()
        assertEquals(1, releases.get(), "control: the release landed inside the restart")
        assertNull(l.engine.livePlayer)
        assertEquals(0, l.recorder.completions.get())
        finish(l)
    }

    @Test
    fun `a release from another thread during the restart waits for it and frees the handle once`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.seekTo(1_000L)
        val other: AtomicReference<Thread?> = AtomicReference(null)
        val parked = AtomicBoolean(false)
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "start" && other.get() == null) {
                val releasing: Thread = thread { l.engine.release() }
                other.set(releasing)
                // timing-hygiene-ignore: TH2 bound hang deadline of a wait for real threads, never asserted as a time
                val deadline = TimeSource.Monotonic.markNow() + 10.seconds
                while (releasing.state != Thread.State.WAITING && releasing.state != Thread.State.TERMINATED) {
                    check(!deadline.hasPassedNow()) { "the releasing thread neither parked nor returned" }
                    Thread.yield()
                }
                parked.set(releasing.state == Thread.State.WAITING)
            }
        }
        idle()
        val releasing: Thread = assertNotNull(other.get(), "control: the engine restarted the source")
        releasing.join(10_000L)
        assertFalse(releasing.isAlive)
        assertTrue(parked.get(), "release did not wait for the callback that was running")
        assertEquals(0, l.recorder.completions.get())
        finish(l)
    }

    @Test
    fun `a platform that refuses the restart after a dropped end throws nothing out of the callback`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.seekTo(1_000L)
        val refusals = AtomicInteger()
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "start") {
                refusals.incrementAndGet()
                throw IllegalStateException("refused")
            }
        }
        idle()
        assertEquals(1, refusals.get(), "control: the restart was tried")
        assertEquals(0, l.recorder.completions.get())
        finish(l)
    }

    @Test
    fun `a transport storm on another thread against platform ends leaves one free and no report after release`(): Unit =
        runBlocking {
            val seed = 100_002L
            var heardInAll = 0
            repeat(40) { round: Int ->
                val l: Loaded = loaded()
                val released = AtomicBoolean(false)
                val late = AtomicInteger()
                l.engine.setListener(object : PlaybackEngineListener by l.recorder {
                    override fun onCompleted() {
                        if (released.get()) late.incrementAndGet()
                        l.recorder.onCompleted()
                    }
                })
                val failure: AtomicReference<Throwable?> = AtomicReference(null)
                val storm: Thread = thread {
                    val random = Random(seed + round)
                    runCatching {
                        repeat(200) {
                            when (random.nextInt(4)) {
                                0 -> l.engine.start()
                                1 -> l.engine.pause()
                                else -> l.engine.seekTo(random.nextLong(DURATION_MS * 2L))
                            }
                        }
                        l.engine.release()
                        released.set(true)
                    }.onFailure(failure::set)
                }
                val fire: MediaPlayer.OnCompletionListener = assertNotNull(l.shadow.completion.get())
                // timing-hygiene-ignore: TH2 bound hang deadline of a wait for real threads, never asserted as a time
                val deadline = TimeSource.Monotonic.markNow() + 20.seconds
                while (storm.isAlive) {
                    check(!deadline.hasPassedNow()) { "seed $seed round $round: the storm did not end" }
                    fire.onCompletion(l.player)
                    idle()
                }
                fire.onCompletion(l.player)
                idle()
                assertNull(failure.get(), "seed $seed round $round")
                assertEquals(0, late.get(), "seed $seed round $round: a report after release returned")
                heardInAll += l.recorder.completions.get()
                letQueuedFreesRun(l.engine)
                assertEquals(1, l.shadow.releases.get(), "seed $seed round $round: freed exactly once")
            }
            assertTrue(heardInAll > 0, "control: ends did reach the listener, seed $seed")
        }

    @Test
    fun `an end queued behind an earlier seek confirmation is not confirmed away by it`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        // The earlier seek stays unconfirmed by the platform shadow; its confirmation is delivered by hand, queued
        // before the later seek is called, and the end is queued behind it.
        l.shadow.setSeekDelay(-1)
        l.engine.seekTo(1_000L)
        idle()
        val confirm: MediaPlayer.OnSeekCompleteListener =
            assertNotNull(l.shadow.seekComplete.get(), "control: the engine listens for seek completions")
        Handler(Looper.getMainLooper()).post { confirm.onSeekComplete(l.player) }
        advA10NativeEnd(l.player)
        l.engine.seekTo(2_000L)
        idle()
        assertEquals(0, l.recorder.completions.get(), "the later seek superseded the end")
        finish(l)
    }

    @Test
    fun `a seek the platform never confirms costs one end and not the one after it`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        l.shadow.setSeekDelay(-1)
        advA10NativeEnd(l.player)
        l.engine.seekTo(2_000L)
        idle()
        assertEquals(0, l.recorder.completions.get(), "the superseded end")
        advA10NativeEnd(l.player)
        idle()
        assertEquals(1, l.recorder.completions.get(), "the next end is a real one")
        finish(l)
    }

    @Test
    fun `a paused source whose seek lands exactly on the end reports the queued end`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        l.engine.pause()
        l.engine.seekTo(2_000L)
        l.engine.seekTo(DURATION_MS.toLong())
        idle()
        assertEquals(1, l.recorder.completions.get())
        finish(l)
    }

    @Test
    fun `an end after a refused seek is reported`(): Unit = runBlocking {
        val l: Loaded = loaded()
        l.engine.start()
        advA10NativeEnd(l.player)
        val refusals = AtomicInteger()
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "seekTo") {
                refusals.incrementAndGet()
                throw IllegalStateException("refused")
            }
        }
        l.engine.seekTo(2_000L)
        AdvA10ShadowMediaPlayer.trace.set(null)
        idle()
        assertEquals(1, refusals.get(), "control: the seek was refused")
        assertEquals(1, l.recorder.completions.get(), "a seek that moved nothing supersedes nothing")
        finish(l)
    }

    private fun throughPlayer(
        between: (AudioPlayer) -> Unit,
        check: (AudioPlayer, AdvA10ShadowMediaPlayer) -> Unit,
    ): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: AudioPlayer = createAudioPlayer(engine = engine)
        val preparing = CoroutineScope(Dispatchers.Default).async { player.prepare(AudioSource.Remote(URL)) }
        pumpLooperUntil("prepare", bound = 10.seconds) { preparing.isCompleted }
        player.play()
        val platform: MediaPlayer = assertNotNull(engine.livePlayer)
        advA10NativeEnd(platform)
        between(player)
        idle()
        try {
            check(player, advA10Shadow(platform))
        } finally {
            player.release()
            letQueuedFreesRun(engine)
            assertEquals(1, advA10Shadow(platform).releases.get())
        }
    }

    @Test
    fun `through the player stop between the end and its delivery leaves it Ready and silent`(): Unit =
        throughPlayer({ it.stop() }) { player, platform ->
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            assertFalse(platform.playingNow)
        }

    @Test
    fun `through the player pause and seek between the end and its delivery leave it Paused and silent`(): Unit =
        throughPlayer({ it.pause(); it.seekTo(2_000L) }) { player, platform ->
            assertIs<PlayerState.Paused>(player.stateFlow.value)
            assertFalse(platform.playingNow)
        }

    @Test
    fun `through the player a skip back between the end and its delivery goes on playing`(): Unit =
        throughPlayer({ it.seekBackward(5_000L) }) { player, platform ->
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertTrue(platform.playingNow)
        }

    @Test
    fun `through the player replay between the end and its delivery goes on playing`(): Unit =
        throughPlayer({ it.replay() }) { player, platform ->
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertTrue(platform.playingNow)
        }

    @Test
    fun `through the player a skip forward from the end between the end and its delivery completes`(): Unit =
        throughPlayer({ it.seekForward(5_000L) }) { player, _ ->
            assertIs<PlayerState.Completed>(player.stateFlow.value)
        }

    @Test
    fun `through the player unload between the end and its delivery leaves it Idle`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: AudioPlayer = createAudioPlayer(engine = engine)
        val preparing = CoroutineScope(Dispatchers.Default).async { player.prepare(AudioSource.Remote(URL)) }
        pumpLooperUntil("prepare", bound = 10.seconds) { preparing.isCompleted }
        player.play()
        val platform: MediaPlayer = assertNotNull(engine.livePlayer)
        advA10NativeEnd(platform)
        player.seekTo(0L)
        player.unload()
        idle()
        assertIs<PlayerState.Idle>(player.stateFlow.value)
        player.release()
        letQueuedFreesRun(engine)
        assertEquals(1, advA10Shadow(platform).releases.get())
    }

    private companion object {
        const val URL: String = "https://example.test/superseded-end-storm-a10.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
