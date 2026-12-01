package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * PlaybackEngine "Every method except [load] returns without waiting for native work: no blocking I/O, no wait for a
 * load, a release or another thread": `durationMs()` and `positionMs()` called from another thread return within a hard
 * bound while a load is parked in the platform's open (they answer `0`: no handle yet) and while it waits in
 * `prepareAsync` (an in-place read of the published handle).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineGetterAdvA3FixTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: CopyOnWriteArrayList<OpenGate> = CopyOnWriteArrayList()
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gates.forEach { it.open() }
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
        scope.cancel()
    }

    @Test
    fun `the getters answer zero while the open is parked in the platform`() = runBlocking {
        val gate = OpenGate()
        gates.add(gate)
        opener.parkNextBefore(gate)
        val loading = scope.async { runCatching { engine.load(AudioSource.Remote(URL)) } }
        assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "the open never started")

        assertEquals(0L to 0L, readGettersFromAnotherThread(), "nothing is playable before the handle is published")

        assertFalse(loading.isCompleted, "control: the load must still be parked when the getters returned")
        assertEquals(0L, gate.entered.count, "control: the gate was reached (and is still closed: the load is not complete)")
    }

    @Test
    fun `the getters do not wait while the load waits in prepareAsync`() = runBlocking {
        AdvA3ShadowMediaPlayer.manualPrepare.set(true)
        val inPrepare = CountDownLatch(1)
        AdvA3ShadowMediaPlayer.prepareHook.set(Runnable { inPrepare.countDown() })
        val loading = scope.async { runCatching { engine.load(AudioSource.Remote(URL)) } }
        assertTrue(inPrepare.await(10, TimeUnit.SECONDS), "the load never reached prepareAsync")

        val answers: Pair<Long, Long> = readGettersFromAnotherThread()
        // The handle is published and the shadow already knows the length: an in-place read may answer it, never block.
        assertTrue(answers.first in 0L..10_000L && answers.second in 0L..10_000L, "unexpected answers $answers")

        assertFalse(loading.isCompleted, "control: the load must still wait for prepared when the getters returned")
    }

    private fun readGettersFromAnotherThread(): Pair<Long, Long> {
        val answers: AtomicReference<Pair<Long, Long>?> = AtomicReference(null)
        val reader: Thread = thread(name = "adv-a3-getter", isDaemon = true) {
            answers.set(engine.durationMs() to engine.positionMs())
        }
        reader.join(10_000L)
        return answers.get() ?: fail("the getters did not return within the bound: they wait for the load")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a3-getter.mp3"
    }
}
