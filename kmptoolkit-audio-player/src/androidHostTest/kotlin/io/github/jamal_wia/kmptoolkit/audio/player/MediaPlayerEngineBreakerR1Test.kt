package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * A `MediaPlayer` shadow that counts releases and keeps the last non-null platform callback of each kind, so a test
 * can deliver a callback the platform had already dequeued when `release()` cleared the listeners (a real device
 * runs such a callback on the main looper after the clear).
 */
@Implements(MediaPlayer::class)
class BreakerR1ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    private val lastInfoCell: MutableStateFlow<MediaPlayer.OnInfoListener?> = MutableStateFlow(null)
    var lastInfo: MediaPlayer.OnInfoListener?
        get() = lastInfoCell.value
        set(value) {
            lastInfoCell.value = value
        }

    private val lastErrorCell: MutableStateFlow<MediaPlayer.OnErrorListener?> = MutableStateFlow(null)
    var lastError: MediaPlayer.OnErrorListener?
        get() = lastErrorCell.value
        set(value) {
            lastErrorCell.value = value
        }

    private val lastCompletionCell: MutableStateFlow<MediaPlayer.OnCompletionListener?> = MutableStateFlow(null)
    var lastCompletion: MediaPlayer.OnCompletionListener?
        get() = lastCompletionCell.value
        set(value) {
            lastCompletionCell.value = value
        }

    private val lastPreparedCell: MutableStateFlow<MediaPlayer.OnPreparedListener?> = MutableStateFlow(null)
    var lastPrepared: MediaPlayer.OnPreparedListener?
        get() = lastPreparedCell.value
        set(value) {
            lastPreparedCell.value = value
        }

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) lastInfo = listener
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) lastError = listener
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) lastCompletion = listener
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) lastPrepared = listener
        super.setOnPreparedListener(listener)
    }
}

/**
 * Breaker round 1 of group grp-c (ticket 7.0.0, Android audio engine): attacks on [MediaPlayerEngine] derived from
 * PLAN 3.2.2 (the `PlaybackEngine` contract: never call the listener after `release()` returns, a call already running
 * on another thread has returned before `release()` returns; `release()` idempotent; settings work in any state),
 * 5.4 (G4 abandonable open, D2 buffering), 6.2 (the window between the open and the publish) and 6.6 (cancel during
 * `prepareAsync`, info events after release).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [BreakerR1ShadowMediaPlayer::class])
class MediaPlayerEngineBreakerR1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableList<MediaPlayer> = Collections.synchronizedList(mutableListOf())
    private val gates: MutableList<OpenGate> = Collections.synchronizedList(mutableListOf())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val releaseLatches: MutableList<CountDownLatch> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created += player }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(OTHER_URL), ShadowMediaPlayer.MediaInfo(20_000, 0))
        // A preparation delay of -1: prepareAsync never reports prepared by itself, the load stays parked in it.
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_PREPARED_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        ShadowMediaPlayer.setCreateListener(null)
        gates.forEach { it.open() }
        releaseLatches.forEach { it.countDown() }
        engine.release()
    }

    private class Events : PlaybackEngineListener {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun onCompleted() { calls += "completed" }
        override fun onFailed(cause: Throwable) { calls += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { calls += "buffering:$isBuffering" }
    }

    private fun MediaPlayer.shadow(): BreakerR1ShadowMediaPlayer = Shadow.extract(this)

    private fun MediaPlayer.releaseCount(): Int = shadow().releases.get()

    private fun gate(): OpenGate = OpenGate().also { gates += it }

    private fun latch(): CountDownLatch = CountDownLatch(1).also { releaseLatches += it }

    private suspend fun loadFully(url: String) = coroutineScope {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(url)) }.exceptionOrNull() }
        pumpLooperUntil("the load of $url") { loading.isCompleted }
        assertNull(loading.await(), "the load of $url failed")
    }

    private fun idleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---------------------------------------------------------------------------------------------------------
    // Release / cancellation while prepareAsync is pending (6.6 "cancel during prepareAsync").
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Defect class: hang (a load that waits forever on a handle `release()` already freed). The engine's own open path
     * answers a `release()` from another thread by resuming the waiting load ("so it cannot wait forever"), and 6.2 makes a
     * `release()` landing during the load a case the engine must survive. One phase later, while `prepareAsync` runs,
     * `release()` nulls the prepared/error listeners and frees the handle, and nothing ever resumes the load. Turns green
     * when `release()` (or the cleared cell) also ends a load parked in its prepare.
     */
    @Test
    fun `release from another thread while prepareAsync is pending ends the load`() = runTest(timeout = 120.seconds) {
        val loading: Deferred<Throwable?> = async {
            runCatching { engine.load(AudioSource.Remote(NEVER_PREPARED_URL)) }.exceptionOrNull()
        }
        pumpLooperUntil("the handle to be published and preparing") {
            engine.livePlayer?.shadow()?.state == ShadowMediaPlayer.State.PREPARING
        }
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        assertEquals(0, player.releaseCount(), "control: the handle existed and was not released yet")

        engine.release()

        pumpLooperUntil("the engine's IO thread to free the handle") { player.releaseCount() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, player.releaseCount())
        assertNull(engine.livePlayer)
        pumpLooperUntil("the load parked in prepareAsync to end after release()", bound = 10.seconds) { loading.isCompleted }
        assertNotNull(loading.await(), "a load whose handle was released must not succeed")
    }

    /**
     * Defect class: leak / late report. A load cancelled during `prepareAsync` returns, frees its handle exactly once,
     * leaves nothing loaded, and a prepared or error callback the platform had already dequeued reaches nobody.
     */
    @Test
    fun `cancel during prepareAsync frees the handle once and late prepare callbacks reach nobody`() =
        runTest(timeout = 120.seconds) {
            val events = Events()
            engine.setListener(events)
            val loading: Job = launch { engine.load(AudioSource.Remote(NEVER_PREPARED_URL)) }
            pumpLooperUntil("the handle to be published and preparing") {
                engine.livePlayer?.shadow()?.state == ShadowMediaPlayer.State.PREPARING
            }
            val player: MediaPlayer = assertNotNull(engine.livePlayer)
            val shadow: BreakerR1ShadowMediaPlayer = player.shadow()
            val prepared: MediaPlayer.OnPreparedListener = assertNotNull(shadow.lastPrepared, "control: prepare callback set")
            val error: MediaPlayer.OnErrorListener = assertNotNull(shadow.lastError, "control: error callback set")

            loading.cancel()
            pumpLooperUntil("the cancelled load to end") { loading.isCompleted }

            assertTrue(loading.isCancelled)
            pumpLooperUntil("the engine's IO thread to free the handle") { player.releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.releaseCount(), "the handle of the cancelled prepare must be released exactly once")
            assertNull(engine.livePlayer)
            // Callbacks dequeued before the clear, delivered after it: neither may crash nor report.
            prepared.onPrepared(player)
            error.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
            idleMainLooper()
            assertTrue(events.calls.isEmpty(), "a late prepare callback reported: ${events.calls}")
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(1, player.releaseCount(), "a second release must not free the handle again")
        }

    // ---------------------------------------------------------------------------------------------------------
    // The CAS window seen from the other side: after the publish, before the load resumes.
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Defect class: leak (a published handle nobody frees). The task publishes, then the load's coroutine is cancelled
     * before it is dispatched again (its dispatcher is held busy). Whatever path the resumption takes, the published
     * handle must be freed exactly once and the cell must end empty. Turns red if the catch path stopped releasing the
     * cell's handle, or if the publish happened after the token was cleared.
     */
    @Test
    fun `cancellation after the publish but before the load resumes frees the published handle once`() =
        runTest(timeout = 120.seconds) {
            val pool: ExecutorService = Executors.newSingleThreadExecutor()
            val dispatcher: CoroutineDispatcher = pool.asCoroutineDispatcher()
            try {
                val gate: OpenGate = gate()
                opener.parkNextAfter(gate)
                val loading: Job = launch(dispatcher) { engine.load(AudioSource.Remote(URL)) }
                pumpLooperUntil("the open to reach its gate") { gate.entered.count == 0L }
                val busy: CountDownLatch = CountDownLatch(1)
                val unblock: CountDownLatch = latch()
                pool.execute {
                    busy.countDown()
                    unblock.await(30, TimeUnit.SECONDS)
                }
                pumpLooperUntil("the load's dispatcher to be held") { busy.count == 0L }

                gate.open()
                pumpLooperUntil("the open task to publish") { engine.livePlayer != null }
                val published: MediaPlayer = assertNotNull(engine.livePlayer)
                loading.cancel()
                unblock.countDown()
                pumpLooperUntil("the cancelled load to end") { loading.isCompleted }

                assertTrue(loading.isCancelled)
                assertEquals(1, published.releaseCount(), "the published handle must be released exactly once")
                assertNull(engine.livePlayer, "the cancelled load left a reachable handle")
            } finally {
                pool.shutdown()
            }
        }

    /**
     * Defect class: hang or crash on a freed handle. `release()` lands after the publish and before the load resumes; the
     * load then wakes with a handle that is already freed. On a device every call on a released `MediaPlayer` throws
     * `IllegalStateException` (the shadow is set to ASSERT to behave the same). The load must end (with a failure), and
     * the handle is freed exactly once.
     */
    @Test
    fun `release after the publish but before the load resumes ends the load and frees once`() =
        runTest(timeout = 120.seconds) {
            val pool: ExecutorService = Executors.newSingleThreadExecutor()
            val dispatcher: CoroutineDispatcher = pool.asCoroutineDispatcher()
            try {
                val gate: OpenGate = gate()
                opener.parkNextAfter(gate)
                val loading: Deferred<Throwable?> = async(dispatcher) {
                    runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                }
                pumpLooperUntil("the open to reach its gate") { gate.entered.count == 0L }
                created.single().shadow().invalidStateBehavior = ShadowMediaPlayer.InvalidStateBehavior.ASSERT
                val busy: CountDownLatch = CountDownLatch(1)
                val unblock: CountDownLatch = latch()
                pool.execute {
                    busy.countDown()
                    unblock.await(30, TimeUnit.SECONDS)
                }
                pumpLooperUntil("the load's dispatcher to be held") { busy.count == 0L }

                gate.open()
                pumpLooperUntil("the open task to publish") { engine.livePlayer != null }
                val published: MediaPlayer = assertNotNull(engine.livePlayer)
                engine.release()
                unblock.countDown()
                pumpLooperUntil("the load to end after its published handle was released", bound = 10.seconds) {
                    loading.isCompleted
                }

                assertNotNull(loading.await(), "a load whose handle was released must not succeed")
                pumpLooperUntil("the engine's IO thread to free the handle") { published.releaseCount() >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, published.releaseCount())
                assertNull(engine.livePlayer)
            } finally {
                pool.shutdown()
            }
        }

    // ---------------------------------------------------------------------------------------------------------
    // Listener after release: queued callbacks, running callbacks, re-entrancy.
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Defect class: late report. Every steady-state callback the platform had already dequeued when `release()` (or a
     * newer load) cleared the listeners is delivered afterwards, as the main looper would: none may reach the listener.
     * The existing buffering test invokes the shadow's cleared listener (a no-op), so it cannot see a missing fence;
     * this one invokes the captured callbacks themselves. Control: the same callbacks report while current.
     */
    @Test
    fun `steady callbacks dequeued before release or a newer load never reach the listener`() =
        runTest(timeout = 120.seconds) {
            val events = Events()
            engine.setListener(events)
            loadFully(URL)
            val first: MediaPlayer = created.single()
            val shadow: BreakerR1ShadowMediaPlayer = first.shadow()
            val info: MediaPlayer.OnInfoListener = assertNotNull(shadow.lastInfo)
            val error: MediaPlayer.OnErrorListener = assertNotNull(shadow.lastError)
            val completion: MediaPlayer.OnCompletionListener = assertNotNull(shadow.lastCompletion)
            info.onInfo(first, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            assertEquals(listOf("buffering:true"), events.calls.toList(), "control: the captured callbacks report while current")
            events.calls.clear()

            loadFully(OTHER_URL)
            info.onInfo(first, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
            error.onError(first, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
            completion.onCompletion(first)
            assertTrue(events.calls.isEmpty(), "a replaced player's callback reported: ${events.calls}")

            engine.release()
            val second: MediaPlayer = created.last()
            val secondShadow: BreakerR1ShadowMediaPlayer = second.shadow()
            assertNotNull(secondShadow.lastInfo).onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            assertNotNull(secondShadow.lastError).onError(second, MediaPlayer.MEDIA_ERROR_SERVER_DIED, 0)
            assertNotNull(secondShadow.lastCompletion).onCompletion(second)
            assertTrue(events.calls.isEmpty(), "a callback reported after release(): ${events.calls}")
            letQueuedFreesRun(engine)
            assertEquals(listOf(1, 1), created.map { it.releaseCount() })
        }

    /**
     * Defect class: listener called after `release()` returns (PLAN 3.2.2: "A call already running on another thread has
     * returned before release() returns"; `PlaybackEngine.kt:35-36`). A buffering report runs on another thread (the
     * main looper on a device) and is inside the listener when `release()` is called from a third thread. `release()`
     * must not return before that call has returned. The player above relies on it: it stamps a report with its source
     * epoch at entry, and a report whose engine fence passed just before `release()` but whose listener call starts after
     * it would carry the new epoch and settle the next source. Ordering is recorded with a sequence counter; the release
     * thread is only observed (its state), never timed. Turns green when `release()` waits for a running callback, e.g.
     * a lock held around "fence + listener call" in every callback and around the clear in `release()`.
     */
    @Test
    fun `release does not return while a listener call is still running on another thread`() =
        runTest(timeout = 120.seconds) {
            val sequence = AtomicInteger()
            val listenerReturnedAt = AtomicInteger(-1)
            val releaseReturnedAt = AtomicInteger(-1)
            val entered = CountDownLatch(1)
            val go: CountDownLatch = latch()
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() = Unit
                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) {
                    entered.countDown()
                    go.await(30, TimeUnit.SECONDS)
                    listenerReturnedAt.compareAndSet(-1, sequence.incrementAndGet())
                }
            })
            loadFully(URL)
            val player: MediaPlayer = created.single()
            val info: MediaPlayer.OnInfoListener = assertNotNull(player.shadow().lastInfo)

            val callback: Thread = thread(name = "breaker-callback") {
                info.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            }
            pumpLooperUntil("the listener call to start") { entered.count == 0L }
            val releaser: Thread = thread(name = "breaker-release") {
                engine.release()
                releaseReturnedAt.compareAndSet(-1, sequence.incrementAndGet())
            }
            // Either release() returned (the defect) or it is parked waiting for the running call (correct).
            pumpLooperUntil("release() to return or to wait") {
                releaser.state == Thread.State.TERMINATED ||
                    releaser.state == Thread.State.WAITING ||
                    releaser.state == Thread.State.BLOCKED
            }
            go.countDown()
            pumpLooperUntil("both threads to finish") {
                releaser.state == Thread.State.TERMINATED && callback.state == Thread.State.TERMINATED
            }

            assertTrue(
                listenerReturnedAt.get() < releaseReturnedAt.get(),
                "release() returned (seq ${releaseReturnedAt.get()}) before the running listener call returned " +
                    "(seq ${listenerReturnedAt.get()})",
            )
            pumpLooperUntil("the engine's IO thread to free the handle") { player.releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.releaseCount())
        }

    /**
     * Defect class: deadlock / crash on re-entrancy. The listener releases the engine from inside a steady-state error
     * callback (the player does exactly that when it settles on Error and the app unloads synchronously), and clears
     * the listener from inside a buffering callback. Neither may deadlock (bounded), crash, or free the handle twice.
     * Guards any lock a fix for the test above adds: it must be re-entrant for the callback thread.
     */
    @Test
    fun `release and setListener from inside a platform callback neither deadlock nor double free`() =
        runTest(timeout = 120.seconds) {
            val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() { calls += "completed" }
                override fun onFailed(cause: Throwable) {
                    calls += "failed"
                    engine.release()
                }
                override fun onBufferingChanged(isBuffering: Boolean) {
                    calls += "buffering:$isBuffering"
                    engine.setListener(null)
                }
            })
            loadFully(URL)
            val player: MediaPlayer = created.single()
            val shadow: BreakerR1ShadowMediaPlayer = player.shadow()
            val error: MediaPlayer.OnErrorListener = assertNotNull(shadow.lastError)

            val reentrant: Thread = thread(name = "breaker-reentrant") {
                error.onError(player, MediaPlayer.MEDIA_ERROR_SERVER_DIED, 0)
                error.onError(player, MediaPlayer.MEDIA_ERROR_SERVER_DIED, 0)
            }
            pumpLooperUntil("the re-entrant release to finish", bound = 10.seconds) {
                reentrant.state == Thread.State.TERMINATED
            }

            assertEquals(listOf("failed"), calls.toList(), "only the first error may report")
            pumpLooperUntil("the engine's IO thread to free the handle") { player.releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.releaseCount())
            assertNull(engine.livePlayer)

            // The engine stays reusable; a listener cleared from inside its own callback stays cleared.
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() { calls += "completed2" }
                override fun onFailed(cause: Throwable) { calls += "failed2" }
                override fun onBufferingChanged(isBuffering: Boolean) {
                    calls += "buffering2:$isBuffering"
                    engine.setListener(null)
                }
            })
            loadFully(OTHER_URL)
            val second: MediaPlayer = created.last()
            val info: MediaPlayer.OnInfoListener = assertNotNull(second.shadow().lastInfo)
            val inner: Thread = thread(name = "breaker-reentrant-2") {
                info.onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                info.onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
            }
            pumpLooperUntil("the re-entrant setListener to finish", bound = 10.seconds) {
                inner.state == Thread.State.TERMINATED
            }
            assertEquals(listOf("failed", "buffering2:true"), calls.toList())
        }

    // ---------------------------------------------------------------------------------------------------------
    // Settings across loads.
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Defect class: lost update. Volume and looping set while the open is still blocked (nothing published) and while
     * the handle is published but still preparing, then a cancelled load in between: the next load that completes must
     * carry the last values (PLAN 4: "applied after each load"). Turns red if the settings were applied only to the
     * live handle, or read before the last write.
     */
    @Test
    fun `settings set while opening and while preparing survive into the loaded handle and past a cancelled load`() =
        runTest(timeout = 120.seconds) {
            // Set while the open is blocked.
            val gate: OpenGate = gate()
            opener.parkNextBefore(gate)
            val first: Deferred<Throwable?> = async {
                runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
            }
            pumpLooperUntil("the open to reach its gate") { gate.entered.count == 0L }
            engine.setVolume(0.25f)
            engine.setLooping(true)
            gate.open()
            pumpLooperUntil("the first load") { first.isCompleted }
            assertNull(first.await())
            val a: BreakerR1ShadowMediaPlayer = created.single().shadow()
            assertEquals(0.25f, a.leftVolume)
            assertEquals(0.25f, a.rightVolume)
            assertTrue(created.single().isLooping)

            // Set while the next handle is published but still preparing, then that load is cancelled.
            val parked: Job = launch(start = CoroutineStart.DEFAULT) { engine.load(AudioSource.Remote(NEVER_PREPARED_URL)) }
            pumpLooperUntil("the second handle to be preparing") {
                engine.livePlayer?.shadow()?.state == ShadowMediaPlayer.State.PREPARING
            }
            engine.setVolume(0.5f)
            engine.setLooping(false)
            parked.cancel()
            pumpLooperUntil("the cancelled load") { parked.isCompleted }
            engine.setVolume(0.75f)

            loadFully(OTHER_URL)
            val c: BreakerR1ShadowMediaPlayer = created.last().shadow()
            assertEquals(3, created.size)
            assertEquals(0.75f, c.leftVolume, "the last volume must reach the next loaded handle")
            assertEquals(0.75f, c.rightVolume)
            assertEquals(false, created.last().isLooping, "the last looping value must reach the next loaded handle")
            letQueuedFreesRun(engine)
            assertEquals(listOf(1, 1, 0), created.map { it.releaseCount() })
        }

    private companion object {
        const val URL: String = "https://example.test/breaker-c-a.mp3"
        const val OTHER_URL: String = "https://example.test/breaker-c-b.mp3"
        const val NEVER_PREPARED_URL: String = "https://example.test/breaker-c-never.mp3"
    }
}
