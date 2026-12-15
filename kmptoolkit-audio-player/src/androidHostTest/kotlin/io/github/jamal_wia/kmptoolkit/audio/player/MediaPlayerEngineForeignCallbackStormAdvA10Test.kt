package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
 * Competition unit A, round 10 (hostile platform): every callback the engine ever installed, delivered repeatedly, late
 * and from a foreign thread while loads are cancelled and released, and re-entry from the completion callback. Contract
 * sources: PlaybackEngine "[load] honors cancellation and returns promptly", "Cancelled, it leaves nothing loaded",
 * "Never call the listener after release returns", "Any method may be called from any thread", "The platform's own
 * teardown ... finish afterwards on a thread the engine owns, exactly once".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineForeignCallbackStormAdvA10Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun shadowFor(player: MediaPlayer): AdvA9ShadowMediaPlayer = Shadow.extract(player)

    /** Delivers every listener [player] was ever given, in a seeded order. */
    private fun deliverAll(player: MediaPlayer, random: Random) {
        val shadow: AdvA9ShadowMediaPlayer = shadowFor(player)
        val calls: MutableList<() -> Unit> = mutableListOf()
        shadow.prepared.forEach { listener -> calls += { listener.onPrepared(player) } }
        shadow.errors.forEach { listener -> calls += { listener.onError(player, 1, 2) } }
        shadow.infos.forEach { listener -> calls += { listener.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0) } }
        shadow.completions.forEach { listener -> calls += { listener.onCompletion(player) } }
        calls.shuffle(random)
        calls.forEach { it() }
    }

    @Test
    fun `foreign repeated callbacks against cancel and release end every load and report nothing after release`(): Unit =
        runBlocking {
            val seed = 100_003L
            var succeeded = 0
            var failed = 0
            var reports = 0
            repeat(80) { round: Int ->
                created.clear()
                val random = Random(seed + round)
                val engine = MediaPlayerEngine(context)
                val released = AtomicBoolean(false)
                val late = AtomicInteger()
                val heard = AtomicInteger()
                engine.setListener(object : PlaybackEngineListener {
                    private fun hear() {
                        if (released.get()) late.incrementAndGet()
                        heard.incrementAndGet()
                    }
                    override fun onCompleted() = hear()
                    override fun onFailed(cause: Throwable) = hear()
                    override fun onBufferingChanged(isBuffering: Boolean) = hear()
                })
                // Undispatched: load has taken the engine before the pump loop below can release or cancel it.
                // A cancellation that lands after load's last check is met by a load that has already returned: the
                // caller sees the cancellation, and the source is the caller's to release. Only a load that threw
                // promises to leave nothing.
                val loadReturned = AtomicBoolean(false)
                val loading = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
                    engine.load(AudioSource.Remote(URL))
                    loadReturned.set(true)
                }
                val stop = AtomicBoolean(false)
                val failure: AtomicReference<Throwable?> = AtomicReference(null)
                val storm: Thread = thread {
                    val own = Random(seed * 31 + round)
                    runCatching { while (!stop.get()) created.toList().forEach { deliverAll(it, own) } }
                        .onFailure(failure::set)
                }
                val disturbance: Int = random.nextInt(3)
                val after: Int = random.nextInt(200)
                var spins = 0
                try {
                    pumpLooperUntil("seed $seed round $round: the load ends", bound = 10.seconds) {
                        if (spins++ == after % 4) {
                            if (disturbance == 1) loading.cancel()
                            if (disturbance == 2) {
                                engine.release()
                                released.set(true)
                            }
                        }
                        loading.isCompleted
                    }
                    val outcome: Throwable? = runCatching { loading.await() }.exceptionOrNull()
                    if (outcome == null) succeeded++ else failed++
                    if (!loadReturned.get()) assertNull(engine.livePlayer, "seed $seed round $round: $outcome left a source")
                    engine.release()
                    released.set(true)
                } finally {
                    stop.set(true)
                    storm.join(10_000L)
                }
                assertTrue(!storm.isAlive, "seed $seed round $round: the callback thread is stuck")
                // Once more after release, from this thread: nobody is told.
                created.toList().forEach { deliverAll(it, random) }
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(failure.get(), "seed $seed round $round")
                assertEquals(0, late.get(), "seed $seed round $round: reports after release returned")
                letQueuedFreesRun(engine)
                pumpLooperUntil("seed $seed round $round: every handle freed", bound = 10.seconds) {
                    created.all { shadowFor(it).releases.get() >= 1 }
                }
                created.forEach { assertEquals(1, shadowFor(it).releases.get(), "seed $seed round $round") }
                reports += heard.get()
            }
            assertTrue(succeeded > 0 && failed > 0, "control: loads succeeded $succeeded and failed $failed, seed $seed")
            assertTrue(reports > 0, "control: callbacks reached the listener, seed $seed")
        }

    @Test
    fun `a seek and a start made from inside the completion report leave the next end reported`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val ends = AtomicInteger()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                ends.incrementAndGet()
                engine.seekTo(0L)
                engine.start()
            }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        val loading = CoroutineScope(Dispatchers.Default).async { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("load", bound = 10.seconds) { loading.isCompleted }
        loading.await()
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        val fire: MediaPlayer.OnCompletionListener = shadowFor(player).completions.last()
        engine.start()
        repeat(3) {
            fire.onCompletion(player)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(3, ends.get())
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, shadowFor(player).releases.get())
    }

    private companion object {
        const val URL: String = "https://example.test/foreign-callbacks-a10.mp3"
    }
}
