package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 4, resource starvation, second class: the engine under exhaustion (more abandoned opens than the engine's open
 * scope can run at once) and under a thread race of `release()` against `load`, checked against "[load] honors
 * cancellation ... Work it abandons frees its own resources when it finishes" and "release frees the loaded source".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA4ShadowMediaPlayer::class])
class MediaPlayerEngineExhaustionAdvA4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.addIfAbsent(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA4ShadowMediaPlayer = Shadow.extract(this)

    /** Reads a private cell of [engine] by its Kotlin property name. */
    private fun cell(engine: MediaPlayerEngine, name: String): Any? =
        MediaPlayerEngine::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(engine)

    @Test
    fun `release racing a load from another thread never hangs it and every handle is freed once`() = runBlocking {
        val seed = 20_261_128L
        val random = Random(seed)
        val engine = MediaPlayerEngine(context)
        val outcomes = IntArray(2) // 0: the load returned, 1: it ended with an exception
        repeat(ITERATIONS) { iteration: Int ->
            val spins: Int = random.nextInt(0, 80_000)
            val go = CompletableDeferred<Unit>()
            val releaser = thread(name = "adv-a4-releaser") {
                runBlocking { go.await() }
                var sink = 0
                for (i in 0 until spins) sink += i
                if (sink == -1) println(sink)
                engine.release()
            }
            val loading = async(Dispatchers.Default) {
                go.complete(Unit)
                runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
            }
            pumpLooperUntil("iteration $iteration (seed $seed, spins $spins): the load must end, not hang") { loading.isCompleted }
            outcomes[if (loading.await() == null) 0 else 1]++
            releaser.join(10_000)
            assertTrue(!releaser.isAlive, "iteration $iteration (seed $seed): the releasing thread must return")
        }
        engine.release()
        pumpLooperUntil("every handle freed") { created.all { it.shadow().releases.get() >= 1 } }
        assertEquals(emptyList(), created.filter { it.shadow().releases.get() != 1 }.map { it.shadow().releases.get() }, "seed $seed")
        assertEquals(null, engine.livePlayer)
        assertEquals(null, (cell(engine, "slot") as MutableStateFlow<*>).value, "the cell is empty")
        assertEquals(null, (cell(engine, "preparing") as MutableStateFlow<*>).value, "no wait left registered")
        assertTrue(created.size >= ITERATIONS / 2, "control: loads really created players (${created.size}), outcomes ${outcomes.toList()}")
    }

    @Test
    fun `no coroutine is left in the open scope after parked opens return`() = runBlocking {
        val gate = OpenGate()
        val scripted = ScriptedOpener(ContextSourceOpener(context))
        val engine = MediaPlayerEngine(context, scripted)
        val scope = cell(engine, "openScope") as kotlinx.coroutines.CoroutineScope
        val root: Job = scope.coroutineContext[Job]!!
        repeat(20) { scripted.parkNextBefore(gate) }
        coroutineScope {
            repeat(20) { index: Int ->
                val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
                pumpLooperUntil("open #$index entered") { scripted.opens.get() == index + 1 }
                job.cancelAndJoin()
            }
        }
        assertEquals(20, root.children.count(), "control: parked opens are children of the open scope")
        gate.open()
        pumpLooperUntil("open scope drained") { root.children.count() == 0 }
        engine.release()
        assertEquals(0, root.children.count())
        assertTrue(created.all { it.shadow().releases.get() == 1 })
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-exhaustion.mp3"
        const val PARKED: Int = 512
        const val QUEUED: Int = 30
        const val ITERATIONS: Int = 400
    }
}
