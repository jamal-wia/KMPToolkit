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
class MediaPlayerEngineHostileEqualsSuspectAdvA1Test {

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
     * PlaybackEngine.setListener is read as "replacing any previous one", and the engine's cell stores the object it is
     * given. A listener whose `equals` throws (a hostile or sloppy value class) must not make `setListener` throw: the
     * pre-7.0.0 engine kept a plain field and never called `equals` on a listener, and `setListener(null)` is what the
     * player runs on every teardown.
     */
    @Test
    fun `detaching a listener whose equals throws does not throw`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val hostile = object : PlaybackEngineListener {
                override fun onCompleted() = Unit
                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
                override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a listener was called")
                override fun hashCode(): Int = throw IllegalStateException("hashCode of a listener was called")
            }
            engine.setListener(hostile)
            val detach: Throwable? = runCatching { engine.setListener(null) }.exceptionOrNull()
            assertNull(detach, "setListener(null) threw: $detach")
            val replace: Throwable? = runCatching {
                engine.setListener(hostile)
                engine.setListener(Sink())
            }.exceptionOrNull()
            assertNull(replace, "replacing the hostile listener threw: $replace")
        }
    }


    private companion object {
        const val URL: String = "https://example.test/adv-a1-suspect.mp3"
        const val NEVER_URL: String = "https://example.test/adv-a1-suspect-never.mp3"
    }
}
