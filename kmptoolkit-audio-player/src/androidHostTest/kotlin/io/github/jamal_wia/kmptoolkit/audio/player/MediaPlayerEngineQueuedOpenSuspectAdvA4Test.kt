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
class MediaPlayerEngineQueuedOpenSuspectAdvA4Test {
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
    fun `opens still queued behind parked ones are not performed for loads that were cancelled`() = runBlocking {
        val opened = AtomicInteger()
        val returned = AtomicInteger()
        val gate = OpenGate()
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
        repeat(PARKED) { scripted.parkNextBefore(gate) }
        try {
            repeat(PARKED) { index: Int ->
                val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
                pumpLooperUntil("open #$index entered the platform") { opened.get() == index + 1 }
                job.cancelAndJoin()
            }
            assertEquals(PARKED, opened.get(), "control: every parked open entered the platform")
            // The engine's open scope is full now: these opens can only queue. Their loads are cancelled before any can run.
            repeat(QUEUED) {
                // undispatched: load runs on this thread up to its suspension in the open, so each one really queues
                val job: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
                job.cancelAndJoin()
            }
            assertEquals(
                PARKED,
                opened.get(),
                "control: the scope is really full, so the queued opens have not entered the platform yet",
            )
            gate.open()
            pumpLooperUntil("every started open returned and every handle was freed") {
                returned.get() == opened.get() && created.isNotEmpty() && created.all { it.shadow().releases.get() >= 1 }
            }
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(
                PARKED,
                opened.get(),
                "a load cancelled while its open was still queued must not perform the platform open " +
                    "(${opened.get() - PARKED} of $QUEUED cancelled loads still opened their source)",
            )
            assertTrue(created.all { it.shadow().releases.get() == 1 }, "every created handle freed exactly once")
        } finally {
            gate.open()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-queued.mp3"
        const val PARKED: Int = 512
        const val QUEUED: Int = 30
    }
}
