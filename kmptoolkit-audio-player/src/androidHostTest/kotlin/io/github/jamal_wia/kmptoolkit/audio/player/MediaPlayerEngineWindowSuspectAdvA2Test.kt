package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * 05-platform-notes.md (Android): "load never returns normally for a source release() already freed". A release on
 * another thread that completes after load's last guard but before load returns leaves a successful load of nothing.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineWindowSuspectAdvA2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: MutableStateFlow<List<OpenGate>> = MutableStateFlow(emptyList())

    @Before
    fun setUp() {
        AdvA2ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gates.value.forEach { it.open() }
        AdvA2ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a release landing after the last guard of load does not leave a successful load of nothing`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                // The hook runs inside the first setOnPreparedListener(null), the engine's first call on the player after
                // its isCurrent guard: a release on another thread completes there, before load returns.
                AdvA2ShadowMediaPlayer.afterPreparedDetach.value = Runnable {
                    val releaser: Thread = thread(name = "adv-a2-window-release") { engine.release() }
                    releaser.join(20_000L)
                    check(releaser.state == Thread.State.TERMINATED) { "the releasing thread hung" }
                }
                val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the load") { loading.isCompleted }
                val outcome: Throwable? = loading.await()
                // D-32: the native free runs on the engine's IO view; wait for it before counting it (same expected values).
                letQueuedFreesRun(engine)
                val player: MediaPlayer = created.value.single()
                assertEquals(1, player.shadow().releases.value, "control: the release of the window ran and freed the handle once")
                assertTrue(
                    outcome != null || engine.livePlayer != null,
                    "load() returned normally although release() had already completed and freed its source",
                )
            }
        }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-suspect.mp3"
    }
}
