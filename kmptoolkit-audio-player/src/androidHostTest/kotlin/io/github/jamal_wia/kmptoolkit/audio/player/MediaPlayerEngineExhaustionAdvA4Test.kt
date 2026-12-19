package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * Round 4, resource starvation, second class: the engine under exhaustion (many abandoned opens parked in the platform),
 * checked against "[load] honors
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
    }
}
