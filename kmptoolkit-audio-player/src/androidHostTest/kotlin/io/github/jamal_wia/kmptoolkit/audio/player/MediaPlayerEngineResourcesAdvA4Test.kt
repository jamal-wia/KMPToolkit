package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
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
 * Round 4, resource starvation, against PlaybackEngine's resource clauses: "release frees the loaded source" and
 * "Work [a cancelled load] abandons frees its own resources when it finishes" (every `MediaPlayer` the engine creates
 * is released exactly once, with its listeners detached), "Never call the listener after release returns", and the
 * reachability promise of the platform notes (a released engine is collectable). Every count has a control that proves
 * the check can fail: a player the test creates and leaves alone is flagged by the very same helper.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA4ShadowMediaPlayer::class])
class MediaPlayerEngineResourcesAdvA4Test {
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

    /** The names of the listener fields of [this] player's shadow that still hold a listener. */
    private fun MediaPlayer.attached(): List<String> = listOf(
        "preparedListener",
        "completionListener",
        "errorListener",
        "infoListener",
    ).filter { name: String ->
        val field = ShadowMediaPlayer::class.java.getDeclaredField(name).also { it.isAccessible = true }
        field.get(shadow()) != null
    }

    /** Players of [created] that were not released exactly once, or still hold a listener. Empty means clean. */
    private fun leaks(): List<String> = created.mapIndexedNotNull { index: Int, player: MediaPlayer ->
        val releases: Int = player.shadow().releases.get()
        val attached: List<String> = player.attached()
        if (releases != 1 || attached.isNotEmpty()) "player #$index releases=$releases attached=$attached" else null
    }

    private suspend fun loadOnce(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    /** The control every leak check below shares: an untouched player with a listener is reported by [leaks]. */
    private fun assertCheckCanFail() {
        val before: Int = created.size
        val stray = MediaPlayer()
        stray.setOnCompletionListener { }
        assertEquals(before + 1, created.size, "control: the create hook must see the stray player")
        assertEquals(1, leaks().size, "control: an unreleased player with a listener must be reported: ${leaks()}")
        stray.release()
        stray.setOnCompletionListener(null)
        assertEquals(emptyList(), leaks(), "control: after release and detach the same check is clean")
    }

    @Test
    fun `a thousand load and release cycles free every handle once and leave no listener attached`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        repeat(CYCLES) { cycle: Int ->
            assertNull(loadOnce(engine), "cycle $cycle: the load must succeed")
            engine.setVolume(0.5f)
            engine.start()
            engine.release()
            assertNull(engine.livePlayer, "cycle $cycle: nothing live after release")
        }
        assertEquals(CYCLES, created.size, "one handle per load")
        assertEquals(emptyList(), leaks(), "every handle freed once, nothing attached")
        assertCheckCanFail()
    }

    @Test
    fun `loads cancelled in every phase leave every handle freed once and no open running`() = runBlocking {
        val seed = 20_261_127L
        val random = Random(seed)
        val opened = AtomicInteger()
        val returned = AtomicInteger()
        val scripted = ScriptedOpener(ContextSourceOpener(context))
        val counting = SourceOpener { player: MediaPlayer, source: AudioSource ->
            opened.incrementAndGet()
            try {
                scripted.open(player, source)
            } finally {
                returned.incrementAndGet()
            }
        }
        val engine = MediaPlayerEngine(context, counting)
        val phases = IntArray(4)
        val parkedHandlesFreedEarly = AtomicInteger()
        repeat(ROUNDS) { round: Int ->
            val phase: Int = random.nextInt(4)
            phases[phase]++
            when (phase) {
                0 -> { // cancelled while the platform blocks in setDataSource
                    val gate = OpenGate()
                    scripted.parkNextBefore(gate)
                    val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
                    check(gate.entered.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "round $round (seed $seed): open never entered" }
                    job.cancelAndJoin()
                    val handle: MediaPlayer = created.last()
                    // control: while the open still blocks, its handle is not yet freed (the count can read 0)
                    if (handle.shadow().releases.get() != 0) parkedHandlesFreedEarly.incrementAndGet()
                    gate.open()
                }
                1 -> { // cancelled while parked in prepareAsync
                    AdvA4ShadowMediaPlayer.manualPrepare.set(true)
                    val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
                    pumpLooperUntil("round $round (seed $seed): the load reaches prepareAsync") {
                        created.lastOrNull()?.let { engine.livePlayer === it } == true
                    }
                    job.cancelAndJoin()
                    AdvA4ShadowMediaPlayer.manualPrepare.set(false)
                }
                2 -> { // completed, then released
                    assertNull(loadOnce(engine), "round $round (seed $seed)")
                    engine.release()
                }
                else -> { // the open fails
                    scripted.failNext(IOException("round $round"))
                    val failure: Throwable? = loadOnce(engine)
                    assertTrue(failure is IOException, "round $round (seed $seed): $failure")
                }
            }
        }
        engine.release()
        pumpLooperUntil("every open returned and every orphan freed its handle") {
            returned.get() == opened.get() && created.all { it.shadow().releases.get() >= 1 }
        }
        assertTrue(phases.all { it > 0 }, "every phase occurred: ${phases.toList()} (seed $seed)")
        assertEquals(0, parkedHandlesFreedEarly.get(), "control: a parked open's handle is not freed before the open returns")
        assertEquals(opened.get(), returned.get(), "no open left running")
        assertNull(engine.livePlayer)
        assertEquals(emptyList(), leaks(), "seed $seed")
        assertCheckCanFail()
    }

    @Test
    fun `a platform that refuses to create players fails each load and the engine recovers`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        AdvA4ShadowMediaPlayer.constructorFailure.set(IllegalStateException("no native handle left"))
        repeat(200) { n: Int ->
            val failure: Throwable? = loadOnce(engine)
            assertTrue(failure is IllegalStateException, "attempt $n: the load must report the refusal, got $failure")
            assertNull(engine.livePlayer)
        }
        assertEquals(200, AdvA4ShadowMediaPlayer.constructorAttempts.get(), "control: every load really tried to construct")
        AdvA4ShadowMediaPlayer.constructorFailure.set(OutOfMemoryError("native"))
        val oom: Throwable? = loadOnce(engine)
        assertTrue(oom is OutOfMemoryError, "an Error of the constructor reaches the caller: $oom")
        AdvA4ShadowMediaPlayer.constructorFailure.set(null)
        assertNull(loadOnce(engine), "the engine loads again once the platform has handles")
        val working: MediaPlayer = created.last()
        assertTrue(engine.livePlayer === working, "control: the working load published the last player the platform made")
        assertEquals(0, working.shadow().releases.get(), "control: the working player is not freed before release")
        engine.release()
        pumpLooperUntil("the engine's IO thread to free the handle") { working.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, working.shadow().releases.get(), "the working player is freed once")
        assertEquals(emptyList(), working.attached())
    }

    @Test
    fun `released engines and their players become collectable`() = runBlocking {
        val engines: MutableList<WeakReference<Any>> = mutableListOf()
        val players: MutableList<WeakReference<Any>> = mutableListOf()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer ->
            // the platform's create hook fires twice per constructor under this shadow: count a player once
            if (players.none { it.get() === player }) players += WeakReference(player)
        }
        val held = MediaPlayerEngine(context) // control: stays strongly reachable
        val heldHandle: Any
        assertNull(loadOnce(held))
        heldHandle = held.livePlayer!!
        repeat(60) { n: Int ->
            val engine = MediaPlayerEngine(context)
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() = Unit
                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            })
            if (n % 3 == 2) {
                AdvA4ShadowMediaPlayer.manualPrepare.set(true)
                val job: Job = launch(Dispatchers.Default, start = CoroutineStart.DEFAULT) { engine.load(AudioSource.Remote(URL)) }
                pumpLooperUntil("load $n reaches prepareAsync") { engine.livePlayer != null }
                job.cancelAndJoin()
                AdvA4ShadowMediaPlayer.manualPrepare.set(false)
            } else {
                assertNull(loadOnce(engine), "load $n")
                engine.start()
            }
            engine.release()
            engine.dispose()
            engines += WeakReference(engine)
        }
        pumpLooperUntil("looper drained") { true }
        var alive: Int = engines.size
        for (attempt in 0 until 200) {
            System.gc()
            System.runFinalization()
            alive = engines.count { it.get() != null }
            if (alive == 0) break
            kotlinx.coroutines.yield()
        }
        assertEquals(0, alive, "released engines still reachable")
        val playersAlive: Int = players.count { it.get() != null }
        // control: the held engine's handle is the only player allowed to survive, so the check can see a survivor
        assertEquals(1, playersAlive, "only the control's player survives, got $playersAlive of ${players.size}")
        assertTrue(held.livePlayer === heldHandle, "control: the held engine still has its player")
        held.release()
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-resources.mp3"
        const val CYCLES: Int = 1000
        const val ROUNDS: Int = 300
    }
}
