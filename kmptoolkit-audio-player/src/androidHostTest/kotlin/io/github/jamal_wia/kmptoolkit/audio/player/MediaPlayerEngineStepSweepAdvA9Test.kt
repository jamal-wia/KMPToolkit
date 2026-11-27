package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 9 (lifecycle chaos): a disturbance at every platform call a load makes, each followed by a
 * second load on the same engine. Contract sources: PlaybackEngine "release() takes the loaded source out of service ...
 * from then on nothing is reported for it", "[load] after [release] must work", "[load] honors cancellation ...
 * Cancelled, it leaves nothing loaded", "[load] reports failure by throwing, and must leave nothing playable behind", and
 * "Never call the listener after [release] returns, including callbacks queued on a platform thread".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineStepSweepAdvA9Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    private class Recorder : PlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { events += "buffering $isBuffering" }
    }

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA9ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun runLoad(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to end", bound = 15.seconds) { loading.isCompleted }
        loading.await()
    }

    private suspend fun recordedCalls(): List<String> {
        val names: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        AdvA9ShadowMediaPlayer.trace.set { name: String -> names += name }
        val engine = MediaPlayerEngine(context)
        assertNull(runLoad(engine), "control: the undisturbed load succeeds")
        AdvA9ShadowMediaPlayer.reset()
        engine.release()
        letQueuedFreesRun(engine)
        return names.toList()
    }

    /** Delivers every listener ever installed on [player], as callbacks the platform queued before a detach. */
    private fun deliverStale(player: MediaPlayer) {
        val shadow: AdvA9ShadowMediaPlayer = player.shadow()
        shadow.prepared.forEach { it.onPrepared(player) }
        shadow.errors.forEach { it.onError(player, 1, 2) }
        shadow.infos.forEach {
            it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        }
        shadow.completions.forEach { it.onCompletion(player) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Loads again on [engine] after a disturbed load and checks the new source is live and alone reports. */
    private suspend fun secondLoad(engine: MediaPlayerEngine, first: MediaPlayer, problems: MutableList<String>) {
        val recorder = Recorder()
        engine.setListener(recorder)
        val again: Throwable? = runLoad(engine)
        if (again != null) {
            problems += "the second load failed with $again"
            return
        }
        val second: MediaPlayer = assertNotNull(engine.livePlayer)
        deliverStale(first)
        if (recorder.events.isNotEmpty()) problems += "a stale callback of the first handle was reported: ${recorder.events}"
        recorder.events.clear()
        second.shadow().completions.last().onCompletion(second)
        if (recorder.events.toList() != listOf("completed")) problems += "control: the second handle reports, got ${recorder.events}"
        engine.release()
        letQueuedFreesRun(engine)
        if (second.shadow().releases.get() != 1) problems += "the second handle freed ${second.shadow().releases.get()} times"
    }

    private enum class Disturbance { RELEASE, CANCEL, PLATFORM_RUNTIME, PLATFORM_ISE, PLATFORM_ERROR }

    private fun sweep(disturbance: Disturbance, steps: (List<String>) -> IntRange = { it.indices }) = runBlocking {
        val calls: List<String> = recordedCalls()
        assertTrue(calls.size >= 8, "control: the load makes many platform calls ($calls)")
        val failures: MutableList<String> = mutableListOf()
        var succeeded = 0
        var ended = 0
        for (k: Int in steps(calls)) {
            created.clear()
            val engine = MediaPlayerEngine(context)
            val first = Recorder()
            engine.setListener(first)
            val seen = AtomicInteger()
            val fired = AtomicBoolean(false)
            val self: AtomicReference<Deferred<Throwable?>?> = AtomicReference(null)
            val ready = java.util.concurrent.CountDownLatch(1)
            AdvA9ShadowMediaPlayer.trace.set { _: String ->
                if (seen.getAndIncrement() == k && fired.compareAndSet(false, true)) {
                    when (disturbance) {
                        Disturbance.RELEASE -> engine.release()
                        Disturbance.CANCEL -> {
                            check(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            self.get()!!.cancel()
                        }
                        Disturbance.PLATFORM_RUNTIME -> throw SecurityException("call $k refused")
                        Disturbance.PLATFORM_ISE -> throw IllegalStateException("call $k in a wrong state")
                        Disturbance.PLATFORM_ERROR -> throw LinkageError("call $k died")
                    }
                }
            }
            val outcome: Throwable? = coroutineScope {
                var failure: Throwable? = null
                val loading = async(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        engine.load(AudioSource.Remote(URL))
                    } catch (thrown: Throwable) {
                        failure = thrown
                    }
                    failure
                }
                self.set(loading)
                ready.countDown()
                loading.start()
                pumpLooperUntil("the disturbed load to end (call #$k ${calls[k]})", bound = 15.seconds) { loading.isCompleted }
                loading.join()
                failure
            }
            AdvA9ShadowMediaPlayer.reset()
            letQueuedFreesRun(engine)
            val problems: MutableList<String> = mutableListOf()
            assertTrue(fired.get(), "control: the disturbance fired at call #$k (${calls[k]})")
            val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: one handle for k=$k")
            if (outcome == null) {
                succeeded++
                // Only a refused volume or looping setting is swallowed (docs 05).
                if (!(disturbance == Disturbance.PLATFORM_ISE && calls[k] in setOf("volume", "looping"))) {
                    problems += "the load returned normally"
                }
                engine.release()
                letQueuedFreesRun(engine)
            } else {
                ended++
                val expected: Boolean = when (disturbance) {
                    Disturbance.RELEASE, Disturbance.CANCEL -> outcome is CancellationException
                    Disturbance.PLATFORM_RUNTIME -> outcome is SecurityException
                    Disturbance.PLATFORM_ISE -> outcome is IllegalStateException
                    Disturbance.PLATFORM_ERROR -> outcome is LinkageError
                }
                if (!expected) problems += "ended with $outcome"
                if (engine.livePlayer != null) problems += "a handle stays loaded"
            }
            if (player.shadow().releases.get() != 1) problems += "freed ${player.shadow().releases.get()} times"
            if (first.events.isNotEmpty()) problems += "reported during or after the disturbed load: ${first.events}"
            secondLoad(engine, player, problems)
            if (problems.isNotEmpty()) failures += "call #$k (${calls[k]}): ${problems.joinToString()}"
        }
        assertTrue(ended > 0, "control: the disturbance ends at least one load (ended $ended, succeeded $succeeded)")
        assertEquals(emptyList(), failures, "calls: $calls")
    }

    @Test
    fun `a release at every platform call leaves a clean engine for the next load`() = sweep(Disturbance.RELEASE)

    /** The calls made before and at the start of the preparation (the cancellation of a later step is another test). */
    @Test
    fun `a cancellation at every platform call up to prepareAsync leaves a clean engine for the next load`() =
        sweep(Disturbance.CANCEL) { calls -> 0..calls.indexOf("prepareAsync") }

    @Test
    fun `a platform that refuses any call of a load fails it and leaves a clean engine`() = sweep(Disturbance.PLATFORM_RUNTIME)

    @Test
    fun `a platform wrong state at any call is a failure or a swallowed setting and leaves a clean engine`() =
        sweep(Disturbance.PLATFORM_ISE)

    @Test
    fun `an Error out of any platform call of a load leaves a clean engine`() = sweep(Disturbance.PLATFORM_ERROR)

    private companion object {
        const val URL: String = "https://example.test/step-sweep-a9.mp3"
    }
}
