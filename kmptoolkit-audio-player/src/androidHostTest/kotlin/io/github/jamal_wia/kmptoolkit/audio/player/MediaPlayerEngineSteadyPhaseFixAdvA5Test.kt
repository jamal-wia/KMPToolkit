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

/** A platform that refuses each setter of the steady phase of `load`; counts releases per instance. */
@Implements(MediaPlayer::class)
class AdvA5FixHostileShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()
    private val errorInstalls: AtomicInteger = AtomicInteger()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener == null) preparedDetachFailure.get()?.let { throw it }
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        // The first non-null install belongs to the wait phase and must work; the second is the steady one.
        if (listener != null && errorInstalls.incrementAndGet() >= 2) errorFailure.get()?.let { throw it }
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setLooping(looping: Boolean) {
        loopingFailure.get()?.let { throw it }
        super.setLooping(looping)
    }

    companion object {
        val preparedDetachFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val errorFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val loopingFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        fun reset() { preparedDetachFailure.set(null); errorFailure.set(null); loopingFailure.set(null) }
    }
}

/**
 * Round 5 fix, invariant of PlaybackEngine.load: "reports failure by throwing, and must leave nothing playable behind
 * when it does". Every setter of the steady phase (prepared detach, looping, steady error listener) is refused in turn;
 * the volume and completion setters are covered by the breaker class. A control proves a load without refusal publishes.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA5FixHostileShadowMediaPlayer::class])
class MediaPlayerEngineSteadyPhaseFixAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA5FixHostileShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA5FixHostileShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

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
        val shadow: AdvA5FixHostileShadowMediaPlayer = Shadow.extract(handle)
        pumpLooperUntil("the engine's IO thread to free the handle") { shadow.releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, shadow.releases.get(), "$what: the handle of the failed load must be freed exactly once")
    }

    @Test
    fun `a platform that refuses to detach the prepared listener leaves nothing loaded when load throws`() = runBlocking {
        AdvA5FixHostileShadowMediaPlayer.preparedDetachFailure.set(IllegalArgumentException("prepared detach refused"))
        assertNothingLeftBehind(loadOnce(), "prepared listener detach")
    }

    @Test
    fun `a platform that refuses looping leaves nothing loaded when load throws`() = runBlocking {
        engine.setLooping(true)
        AdvA5FixHostileShadowMediaPlayer.loopingFailure.set(IllegalArgumentException("looping refused"))
        assertNothingLeftBehind(loadOnce(), "looping application")
    }

    @Test
    fun `a platform that refuses the steady error listener leaves nothing loaded when load throws`() = runBlocking {
        AdvA5FixHostileShadowMediaPlayer.errorFailure.set(IllegalArgumentException("error listener refused"))
        assertNothingLeftBehind(loadOnce(), "steady error listener")
    }

    @Test
    fun `control - a load without any refusal publishes its handle and a later load after a refusal works`() = runBlocking {
        assertNull(loadOnce())
        assertNotNull(engine.livePlayer, "control: an unrefused load publishes")
        engine.release()
        AdvA5FixHostileShadowMediaPlayer.errorFailure.set(IllegalArgumentException("error listener refused"))
        assertNotNull(loadOnce())
        assertNull(engine.livePlayer)
        AdvA5FixHostileShadowMediaPlayer.reset()
        assertNull(loadOnce(), "the engine is reusable after a refused load")
        assertNotNull(engine.livePlayer)
        Unit
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-fix.mp3"
    }
}
