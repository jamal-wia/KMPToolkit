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
class MediaPlayerEngineListenerEqualsSuspectAdvA1Test {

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

    @Test
    fun `an equal but distinct listener replaces the first for every kind of event`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val player: MediaPlayer = loadOnce()
            val shadow: AdvA1ShadowMediaPlayer = player.shadow()
            val first = TaggedSink("same")
            val second = TaggedSink("same")
            assertEquals(first, second, "control: the two sinks are equal, the premise of the attack")

            engine.setListener(first)
            engine.setListener(second)
            assertNotNull(shadow.completion.value).onCompletion(player)
            assertNotNull(shadow.info.value).onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            assertNotNull(shadow.error.value).onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)

            assertEquals(1, second.completions.value, "the sink installed last must hear the completion")
            assertEquals(1, second.bufferings.value, "the sink installed last must hear the buffering event")
            assertEquals(1, second.failures.value, "the sink installed last must hear the failure")
            assertEquals(0, first.completions.value, "the replaced sink must not hear the completion")
            assertEquals(0, first.bufferings.value, "the replaced sink must not hear the buffering event")
            assertEquals(0, first.failures.value, "the replaced sink must not hear the failure")
        }
    }


    private companion object {
        const val URL: String = "https://example.test/adv-a1-suspect.mp3"
        const val NEVER_URL: String = "https://example.test/adv-a1-suspect-never.mp3"
    }
}
