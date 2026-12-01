package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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

@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineReleaseAfterPreparedSuspectAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer ->
            created.update { it + player }
        }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private data class TaggedSink(val tag: String) : PlaybackEngineListener {
        val completions: MutableStateFlow<Int> = MutableStateFlow(0)
        val failures: MutableStateFlow<Int> = MutableStateFlow(0)
        val bufferings: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun onCompleted() { completions.update { it + 1 } }
        override fun onFailed(cause: Throwable) { failures.update { it + 1 } }
        override fun onBufferingChanged(isBuffering: Boolean) { bufferings.update { it + 1 } }
    }

    private class Sink : PlaybackEngineListener {
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private suspend fun CoroutineScope.loadOnce(): MediaPlayer {
        val loading: Job = launch { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("the load") { loading.isCompleted }
        return created.value.last()
    }

    private suspend fun CoroutineScope.startNeverPreparedLoad(): Pair<Deferred<Throwable?>, MediaPlayer> {
        val before: Int = created.value.size
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to park in prepareAsync") {
            created.value.size > before && created.value.last().shadow().state == ShadowMediaPlayer.State.PREPARING
        }
        return loading to created.value.last()
    }

    private fun MediaPlayer.shadow(): AdvA1ShadowMediaPlayer = Shadow.extract(this)

    /**
     * PLAN 3.2.2 / D-4: "release() frees the loaded source" and a release during the load ends the waiting load. The
     * prepared callback has already run and resumed the load (the resume is queued on the caller's dispatcher), and
     * `release()` returns before the load coroutine continues. The load must not then report success for a source
     * `release()` already freed: `load` returning normally promises a loaded source.
     */
    @Test
    fun `a release landing after the prepared callback resumed the load does not leave a successful load of nothing`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val (loading: Deferred<Throwable?>, player: MediaPlayer) = startNeverPreparedLoad()
                val prepared: MediaPlayer.OnPreparedListener = assertNotNull(player.shadow().prepared.value)

                prepared.onPrepared(player)
                engine.release()
                pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value, "control: release() freed the handle once")
                assertNull(engine.livePlayer, "control: nothing is published after release()")

                pumpLooperUntil("the load to settle") { loading.isCompleted }
                val outcome: Throwable? = loading.await()
                assertTrue(
                    outcome != null || engine.livePlayer != null,
                    "load() returned normally although release() had already freed its source (livePlayer is null)",
                )
            }
        }


    private companion object {
        const val URL: String = "https://example.test/adv-a1-suspect.mp3"
        const val NEVER_URL: String = "https://example.test/adv-a1-suspect-never.mp3"
    }
}
