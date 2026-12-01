package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * A `MediaPlayer` shadow of competition unit A: keeps the latest non-null steady callbacks of each instance, so a test
 * can fire them by hand, and counts releases and the volume bits last applied. Self-contained on purpose: it uses only
 * the `MediaPlayerEngine(context)` constructor, so the same class compiles against the pre-7.0.0 engine.
 */
@Implements(MediaPlayer::class)
class AdvA1ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: MutableStateFlow<Int> = MutableStateFlow(0)
    val completion: MutableStateFlow<MediaPlayer.OnCompletionListener?> = MutableStateFlow(null)
    val error: MutableStateFlow<MediaPlayer.OnErrorListener?> = MutableStateFlow(null)
    val info: MutableStateFlow<MediaPlayer.OnInfoListener?> = MutableStateFlow(null)
    val prepared: MutableStateFlow<MediaPlayer.OnPreparedListener?> = MutableStateFlow(null)
    val volumeBits: MutableStateFlow<Long?> = MutableStateFlow(null)

    @Implementation(methodName = "release")
    override fun _release() {
        releases.update { it + 1 }
        super._release()
    }

    @Implementation
    override fun prepareAsync() {
        prepareFailure.value?.let { throw it }
        // The platform's own answer for a released player (native code throws IllegalStateException); the stock
        // shadow lets it through, which would hide what the engine does when a release lands before its prepare.
        if (releases.value > 0) throw IllegalStateException("prepareAsync called on a released MediaPlayer")
        super.prepareAsync()
    }

    companion object {
        /** When set, every `prepareAsync` of every instance throws it (a player in a state the platform refuses). */
        val prepareFailure: MutableStateFlow<RuntimeException?> = MutableStateFlow(null)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completion.value = listener
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) error.value = listener
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) info.value = listener
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) prepared.value = listener
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        volumeBits.value = (left.toRawBits().toLong() shl 32) or (right.toRawBits().toLong() and 0xFFFFFFFFL)
        super.setVolume(left, right)
    }
}

/**
 * Named target of unit A (D-9, SYNC.md): the listener cell of `MediaPlayerEngine`. Contract sentence
 * ([PlaybackEngine.setListener]): "Installs the callback sink for asynchronous events, replacing any previous one."
 * Two listeners that are `equals()` to each other but are different objects must still be a replacement: the second
 * one receives the events and the first one no longer does. A state cell that stores the listener itself drops the
 * second write as an equal value.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineListenerCellAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer ->
            created.update { it + player }
        }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    /** Equal by [tag] only; the events are kept in the body so that two equal instances stay distinguishable. */
    private data class TaggedSink(val tag: String) : PlaybackEngineListener {
        val completions: MutableStateFlow<Int> = MutableStateFlow(0)
        val failures: MutableStateFlow<Int> = MutableStateFlow(0)
        val bufferings: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun onCompleted() { completions.update { it + 1 } }
        override fun onFailed(cause: Throwable) { failures.update { it + 1 } }
        override fun onBufferingChanged(isBuffering: Boolean) { bufferings.update { it + 1 } }
    }

    private suspend fun CoroutineScope.loadOnce(): MediaPlayer {
        val loading: Job = launch { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("the load") { loading.isCompleted }
        return created.value.last()
    }

    private fun MediaPlayer.shadow(): AdvA1ShadowMediaPlayer =
        org.robolectric.shadow.api.Shadow.extract(this)

    @Test
    fun `an equal listener installed after a detach is the one that hears the next event`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val player: MediaPlayer = loadOnce()
            val shadow: AdvA1ShadowMediaPlayer = player.shadow()
            val first = TaggedSink("same")
            val second = TaggedSink("same")
            engine.setListener(first)
            engine.setListener(null)
            engine.setListener(second)

            assertNotNull(shadow.completion.value).onCompletion(player)

            assertEquals(1, second.completions.value)
            assertEquals(0, first.completions.value, "the detached sink must stay silent")
        }
    }

    @Test
    fun `control - two unequal listeners replace each other`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val player: MediaPlayer = loadOnce()
            val shadow: AdvA1ShadowMediaPlayer = player.shadow()
            val first = TaggedSink("a")
            val second = TaggedSink("b")
            engine.setListener(first)
            engine.setListener(second)

            assertNotNull(shadow.completion.value).onCompletion(player)

            assertEquals(1, second.completions.value)
            assertEquals(0, first.completions.value)
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a1-listener.mp3"
    }
}
