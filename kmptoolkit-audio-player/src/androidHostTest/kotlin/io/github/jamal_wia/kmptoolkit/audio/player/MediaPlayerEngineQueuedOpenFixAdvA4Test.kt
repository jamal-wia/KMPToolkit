package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
 * The fixer's neighbours of A4-1. PlaybackEngine "[load] honors cancellation" and the engine's invariant that a load
 * which left (cancelled, released, superseded) before its open began never touches the platform: the open scope runs
 * at most 512 opens at once, so a task can wait in its queue; the check happens where the work starts. Each test fills
 * the scope with parked opens first, so the loads under test can only queue.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA4ShadowMediaPlayer::class])
class MediaPlayerEngineQueuedOpenFixAdvA4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val opened: AtomicInteger = AtomicInteger()
    private val returned: AtomicInteger = AtomicInteger()
    private val gate: OpenGate = OpenGate()
    private val scripted: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(
        context,
        SourceOpener { player: MediaPlayer, source: AudioSource ->
            opened.incrementAndGet()
            try {
                scripted.open(player, source)
            } finally {
                returned.incrementAndGet()
            }
        },
    )

    @Before
    fun setUp() {
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.addIfAbsent(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gate.open()
        engine.release()
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA4ShadowMediaPlayer = Shadow.extract(this)

    /** Parks [PARKED] opens in the platform (their loads cancelled), so the open scope has no free slot left. */
    private suspend fun kotlinx.coroutines.CoroutineScope.fillScope() {
        repeat(PARKED) { scripted.parkNextBefore(gate) }
        repeat(PARKED) { index: Int ->
            val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("open #$index entered the platform") { opened.get() == index + 1 }
            job.cancelAndJoin()
        }
        assertEquals(PARKED, opened.get(), "control: every parked open entered the platform")
    }

    private suspend fun awaitAllFreed() {
        pumpLooperUntil("every started open returned and every handle was freed") {
            returned.get() == opened.get() && created.isNotEmpty() && created.all { it.shadow().releases.get() >= 1 }
        }
    }

    @Test
    fun `a load released while its open is queued ends cancelled and never opens`() = runBlocking {
        fillScope()
        val queued: Deferred<Throwable?> = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
        }
        engine.release()
        assertEquals(PARKED, opened.get(), "control: the scope is full, the queued open has not started")
        gate.open()
        val ended: Throwable? = queued.await()
        awaitAllFreed()
        assertIs<CancellationException>(ended, "a release ends the load it overtook with a CancellationException")
        assertEquals(PARKED, opened.get(), "a load released while its open was queued must not open its source")
        assertTrue(created.all { it.shadow().releases.get() == 1 }, "every created handle freed exactly once")
    }

    @Test
    fun `a wanted load queued behind parked opens still opens and completes`() = runBlocking {
        fillScope()
        val wanted: Deferred<Throwable?> = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
        }
        assertEquals(PARKED, opened.get(), "control: the scope is full, the wanted open is queued")
        gate.open()
        pumpLooperUntil("the wanted load finished") { wanted.isCompleted }
        assertEquals(null, wanted.await(), "the queued load of a caller that stayed must succeed")
        assertEquals(PARKED + 1, opened.get(), "control: the wanted load did open its source")
        assertTrue(engine.durationMs() > 0L, "the wanted load published a live source")
    }

    @Test
    fun `loads cancelled at the moment their queued open is dequeued open at most once and leak nothing`() = runBlocking {
        fillScope()
        val loads: List<Job> = List(QUEUED) {
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
        }
        assertEquals(PARKED, opened.get(), "control: the scope is full, every one of them is queued")
        // The gate opens on another thread while the loads are being cancelled: the queued tasks are dequeued
        // as the parked ones return, racing the cancellations.
        val opener = thread(name = "adv-a4-gate") { gate.open() }
        loads.forEach { it.cancelAndJoin() }
        opener.join(JOIN_BOUND_MS)
        awaitAllFreed()
        engine.release()
        assertTrue(opened.get() in PARKED..(PARKED + QUEUED), "control: no open beyond the queued ones (${opened.get()})")
        assertTrue(created.all { it.shadow().releases.get() == 1 }, "every created handle freed exactly once")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-queued-fix.mp3"
        const val PARKED: Int = 512
        const val QUEUED: Int = 30
        const val JOIN_BOUND_MS: Long = 10_000L
    }
}
