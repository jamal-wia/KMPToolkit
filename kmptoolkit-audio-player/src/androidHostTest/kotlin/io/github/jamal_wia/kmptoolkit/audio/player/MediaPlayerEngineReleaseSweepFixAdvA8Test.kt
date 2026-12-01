package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8 (fixer's variant of the breaker's sweep, which asked that the call a release lands in
 * not even be entered: impossible for the call already running): a `release()` landing inside each platform call a load makes after its wait was
 * registered (swept one call at a time). Contract sources: PlaybackEngine "release() takes the loaded source out of
 * service before it returns ... from then on nothing is reported for it", "[load] ... Cancelled, it leaves nothing
 * loaded"; docs 05 "release() also ends a load that is waiting for the platform to prepare"; PLAN 6.2 (freed exactly once).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA8SweepShadowMediaPlayer::class])
class MediaPlayerEngineReleaseSweepFixAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA8SweepShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA8SweepShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA8SweepShadowMediaPlayer = Shadow.extract(this)

    private suspend fun runLoad(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to end", bound = 15.seconds) { loading.isCompleted }
        loading.await()
    }

    /** The platform calls an undisturbed load makes on its handle, in order. */
    private suspend fun recordedCalls(): List<String> {
        val names: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        AdvA8SweepShadowMediaPlayer.trace.set { name: String -> names += name }
        val engine = MediaPlayerEngine(context)
        assertNull(runLoad(engine), "control: the undisturbed load succeeds")
        AdvA8SweepShadowMediaPlayer.reset()
        engine.release()
        letQueuedFreesRun(engine)
        return names.toList()
    }

    /**
     * For every platform call of the load (index `k`): a release lands inside that call, from the load's own thread, with
     * the native free awaited by the barrier. Whatever `k`, the load must end with a `CancellationException`, the handle
     * must be freed once, nothing may stay loaded, and no `prepareAsync` may reach the released handle.
     */
    @Test
    fun `a release inside any platform call of a load ends it with a cancellation and frees once`() = runBlocking {
        val calls: List<String> = recordedCalls()
        assertTrue(calls.size >= 8, "control: the load makes many platform calls ($calls)")
        val failures: MutableList<String> = mutableListOf()
        for (k: Int in calls.indices) {
            created.clear()
            val engine = MediaPlayerEngine(context)
            val seen = AtomicInteger()
            val fired = AtomicBoolean(false)
            val freed = CountDownLatch(1)
            AdvA8SweepShadowMediaPlayer.releasedLatch.set(freed)
            AdvA8SweepShadowMediaPlayer.trace.set { _: String ->
                if (seen.getAndIncrement() == k && fired.compareAndSet(false, true)) {
                    engine.release()
                    // the native free has run before the load goes on with its next platform call
                    check(freed.await(10, TimeUnit.SECONDS)) { "the native free never ran" }
                }
            }
            val ended: Throwable? = runLoad(engine)
            AdvA8SweepShadowMediaPlayer.reset()
            letQueuedFreesRun(engine)
            val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: one handle for k=$k")
            assertTrue(fired.get(), "control: the release fired at call #$k (${calls[k]})")
            val problems: MutableList<String> = mutableListOf()
            if (ended !is CancellationException) problems += "ended with $ended"
            if (player.shadow().releases.get() != 1) problems += "freed ${player.shadow().releases.get()} times"
            if (engine.livePlayer != null) problems += "a handle stays loaded"
            // A release that lands inside prepareAsync itself (the call already entered, only reachable by a callback
            // that runs inside the platform call) cannot stop that very call: the platform's state error it gets is the
            // release's doing and ends the load as a cancellation, which the first check above holds. Every other call
            // is checked before it is made, so prepareAsync must not follow a release.
            if (calls[k] != "prepareAsync" && player.shadow().prepareAfterRelease.get() != 0) {
                problems += "prepareAsync reached the released handle"
            }
            if (problems.isNotEmpty()) failures += "call #$k (${calls[k]}): ${problems.joinToString()}"
        }
        assertEquals(emptyList(), failures, "calls: $calls")
    }

    private companion object {
        const val URL: String = "https://example.test/release-sweep-a8.mp3"
    }
}
