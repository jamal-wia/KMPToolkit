package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A platform whose steady-state setters can be made to refuse with a runtime exception; counts releases per instance. */
@Implements(MediaPlayer::class)
class AdvA5HostileSetterShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completionFailure.get()?.let { throw it }
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        volumeFailure.get()?.let { throw it }
        super.setVolume(left, right)
    }

    companion object {
        val completionFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val volumeFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        fun reset() { completionFailure.set(null); volumeFailure.set(null) }
    }
}

/**
 * Round 5, contract lawyer. PlaybackEngine: "[load] reports failure by throwing, and must leave nothing playable behind
 * when it does." The steps of `load` after the wait (detach of the prepared listener, the volume and looping
 * application, the steady completion and error listeners) run outside the try block whose catch frees the handle, so a
 * platform that refuses one of them with a runtime exception makes `load` throw while the published handle stays live
 * (same hardening family as A2-3 and A3-2, fixed by consistency).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA5HostileSetterShadowMediaPlayer::class])
class MediaPlayerEngineSteadyPhaseSuspectAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA5HostileSetterShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA5HostileSetterShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.hostile(): AdvA5HostileSetterShadowMediaPlayer = Shadow.extract(this)

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    private suspend fun assertNothingLeftBehind(failure: Throwable?, what: String) {
        assertNotNull(failure, "control: the load must report the refusal ($what)")
        assertEquals(1, created.size, "control: exactly one platform handle was created")
        val handle: MediaPlayer = created.single()
        assertNull(engine.livePlayer, "$what: load threw $failure but its handle is still the live one")
        pumpLooperUntil("the engine's IO thread to free the handle") { handle.hostile().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, handle.hostile().releases.get(), "$what: the handle of the failed load must be freed")
    }

    @Test
    fun `a platform that refuses the steady completion listener leaves nothing loaded when load throws`() = runBlocking {
        AdvA5HostileSetterShadowMediaPlayer.completionFailure.set(RuntimeException("completion listener refused"))
        assertNothingLeftBehind(loadOnce(), "steady completion listener")
    }

    @Test
    fun `a platform that refuses the volume application leaves nothing loaded when load throws`() = runBlocking {
        AdvA5HostileSetterShadowMediaPlayer.volumeFailure.set(IllegalArgumentException("volume refused"))
        assertNothingLeftBehind(loadOnce(), "volume application")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-steady.mp3"
    }
}
