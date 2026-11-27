package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 5, contract lawyer, against the sentences of the PlaybackEngine KDoc and docs/kmptoolkit-audio-player/05
 * (Android): "Transport and settings calls tolerate the wrong state and do not throw", "[seekTo] ... the engine clamps
 * or ignores", "[setVolume] and [setLooping] apply to the loaded source and to every later one until changed",
 * "[release] ... must be idempotent and safe after a failed load", "Never call the listener after [release] returns",
 * "They return 0 when unknown, never a negative or NaN-derived value" and the platform notes' "Seek range" paragraph.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineContractAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    private class Recorder : PlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events.add("completed") }
        override fun onFailed(cause: Throwable) { events.add("failed") }
        override fun onBufferingChanged(isBuffering: Boolean) { events.add("buffering=$isBuffering") }
    }

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    /** Settings and edge values of "setVolume": none of them throws, and the platform receives the request bit for bit. */
    @Test
    fun `any float volume never throws and reaches the platform unchanged`() = runBlocking {
        val values: List<Float> = listOf(
            0f, -0f, 1f, 0.5f, -1f, 2f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE,
        )
        // before any load: remembered, applied by the next load
        for (volume: Float in values) {
            engine.setVolume(volume)
            assertNull(loadOnce(), "load with a remembered volume $volume")
            val player: MediaPlayer = assertNotNull(engine.livePlayer)
            assertEquals(
                volume.toRawBits(), assertNotNull(player.shadow().lastVolume.get(), "volume $volume was never applied").toRawBits(),
                "remembered volume $volume applied by the load",
            )
            // while loaded: applied at once, for every later value too
            for (next: Float in values) {
                engine.setVolume(next)
                assertEquals(
                    next.toRawBits(), assertNotNull(player.shadow().lastVolume.get()).toRawBits(),
                    "volume $next set while loaded",
                )
            }
            engine.release()
        }
        // control: a different value is distinguishable (the check can fail)
        engine.setVolume(0.25f)
        assertNull(loadOnce())
        assertTrue(assertNotNull(engine.livePlayer).shadow().lastVolume.get() != 0.5f, "control: 0.25 is not 0.5")
    }

    /** "[seekTo] ... the engine clamps or ignores it" and the 05 "Seek range" paragraph: saturates, never wraps. */
    @Test
    fun `extreme seek targets saturate and never wrap to an earlier position`() = runBlocking {
        assertNull(loadOnce())
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        val targets: List<Long> = listOf(
            Long.MIN_VALUE, -1L, 0L, 1L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong() + 1L, 1L shl 32, 1L shl 40,
            MAX_ENGINE_POSITION_MS, Long.MAX_VALUE,
        )
        for (target: Long in targets) {
            engine.seekTo(4_000L)
            shadowOf(Looper.getMainLooper()).idle()
            engine.seekTo(target)
            shadowOf(Looper.getMainLooper()).idle()
            val position: Long = engine.positionMs()
            assertTrue(position >= 0L, "target $target left position $position")
            when {
                target <= 0L -> assertEquals(0L, position, "a target at or below zero ($target) goes to the start, not to a wrapped value")
                // a far target must land at the far end (the platform clamps to the duration), never earlier than 4000
                target >= DURATION_MS -> assertTrue(position >= 4_000L, "far target $target wrapped to the earlier position $position")
            }
        }
        // control: the position read really follows a seek (the check can fail)
        engine.seekTo(1_234L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1_234L, engine.positionMs(), "control: a plain seek lands where asked")
        assertEquals(DURATION_MS.toLong(), player.duration.toLong())
    }

    /** "release must be idempotent and safe after a failed load"; "dispose ... exactly once, last"; "returns 0 when unknown". */
    @Test
    fun `release and dispose repeated in every order keep the engine silent and reusable`() = runBlocking {
        val recorder = Recorder()
        engine.setListener(recorder)
        repeat(2) { engine.release() }
        engine.dispose()
        engine.dispose()
        engine.release()
        assertEquals(0L, engine.durationMs()); assertEquals(0L, engine.positionMs())
        engine.start(); engine.pause(); engine.seekTo(5L); engine.setSpeed(2f); engine.setVolume(0.3f); engine.setLooping(true)

        assertFailsWith<Throwable>("a load of a source nobody registered") { engine.load(AudioSource.Remote("https://example.test/none.mp3")) }
        assertNull(engine.livePlayer, "nothing is left behind by a failed load")
        repeat(3) { engine.release() }

        assertNull(loadOnce(), "the engine is reusable after release, a failed load and dispose")
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        assertTrue(player.isLooping, "looping set while nothing was loaded applies to the next source")
        assertEquals(0.3f, player.shadow().lastVolume.get())
        engine.release()
        engine.release()
        engine.dispose()
        pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, player.shadow().releases.get(), "the handle is freed exactly once however often release runs")
        // events of the freed handle reach nobody, a control event on a live handle does
        shadowOf(Looper.getMainLooper()).idle()
        player.shadow().completionAll.get().forEach { it.onCompletion(player) }
        player.shadow().infoAll.get().forEach { it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0) }
        assertEquals(emptyList(), recorder.events.toList(), "nothing after release")
        assertNull(loadOnce())
        val live: MediaPlayer = assertNotNull(engine.livePlayer)
        live.shadow().completionAll.get().last().onCompletion(live)
        assertEquals(listOf("completed"), recorder.events.toList(), "control: a live handle reports")
    }

    /** "ordering": the platform's events of the live handle reach the listener in the order the platform raised them. */
    @Test
    fun `events of the live handle arrive in platform order`() = runBlocking {
        val recorder = Recorder()
        engine.setListener(recorder)
        assertNull(loadOnce())
        val live: MediaPlayer = assertNotNull(engine.livePlayer)
        val shadow: AdvA3ShadowMediaPlayer = live.shadow()
        val info: MediaPlayer.OnInfoListener = shadow.infoAll.get().last()
        val expected: MutableList<String> = mutableListOf()
        for (round: Int in 0 until 50) {
            val start: Boolean = round % 3 != 1
            info.onInfo(live, if (start) MediaPlayer.MEDIA_INFO_BUFFERING_START else MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
            expected.add("buffering=$start")
            if (round % 7 == 0) {
                shadow.completionAll.get().last().onCompletion(live)
                expected.add("completed")
            }
            if (round % 11 == 0) {
                info.onInfo(live, 999, 0) // not ours: not reported
                shadow.errorAll.get().last().onError(live, round, 0)
                expected.add("failed")
            }
        }
        assertEquals(expected, recorder.events.toList(), "events must keep the platform order")
    }

    /** "Transport and settings calls tolerate the wrong state": while the open is parked nothing is published yet. */
    @Test
    fun `calls during a parked open do not throw and release ends the parked load promptly`() = runBlocking {
        val gate = OpenGate()
        val scripted = ScriptedOpener(ContextSourceOpener(context))
        val parkedEngine = MediaPlayerEngine(context, scripted)
        scripted.parkNextBefore(gate)
        try {
            val loading = async(Dispatchers.Default) { runCatching { parkedEngine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the open entered the platform") { gate.entered.count == 0L }
            parkedEngine.start(); parkedEngine.pause(); parkedEngine.seekTo(Long.MAX_VALUE); parkedEngine.setSpeed(Float.NaN)
            parkedEngine.setVolume(Float.NaN); parkedEngine.setLooping(true)
            assertEquals(0L, parkedEngine.durationMs()); assertEquals(0L, parkedEngine.positionMs())
            assertNull(parkedEngine.livePlayer, "control: nothing is published while the open is parked")
            val released = CountDownLatch(1)
            val releaser: Thread = thread(name = "adv-a5-release") { parkedEngine.release(); released.countDown() }
            assertTrue(released.await(10, TimeUnit.SECONDS), "release() waited for a platform call that is parked")
            releaser.join(10_000L)
            gate.open()
            pumpLooperUntil("the load to end") { loading.isCompleted }
            assertNotNull(loading.await(), "a released load must not end normally")
            pumpLooperUntil("the orphan to free its handle") { created.isNotEmpty() && created.all { it.shadow().releases.get() == 1 } }
            assertNull(parkedEngine.livePlayer)
        } finally {
            gate.open()
            parkedEngine.release()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-contract.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
