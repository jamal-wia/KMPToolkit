package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.currentItem

/**
 * Unit I, round 2: a torn down session must not stay reachable. `AvPlayerEngine` KDoc: "release ... tears it down on the
 * main queue"; docs/kmptoolkit-audio-player/05-platform-notes.md: a failed or cancelled load releases its `AVPlayer` and item.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class)
class AvPlayerEngineCollectableAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private suspend fun weakRefsOfTheLoadedSession(engine: AvPlayerEngine): Pair<WeakReference<AVPlayer>, WeakReference<AVPlayerItem>> =
        withContext(Dispatchers.Main) {
            WeakReference(checkNotNull(engine.loadedPlayer)) to WeakReference(checkNotNull(engine.loadedItem))
        }

    private suspend fun collectAll() {
        repeat(4) {
            GC.collect()
            drainMain()
        }
    }

    /**
     * `release()` frees the loaded source: once the teardown ran, nothing keeps the session's player or item alive (the
     * monitor job, the notification observers and the seek completion all hold the session). Control: a player that
     * is still loaded survives the same collections, so the weak references can see a retained session.
     */
    @Test
    fun aReleasedSessionsPlayerAndItemBecomeCollectable() = runPumped {
        val kept: AvPlayerEngine = newEngine()
        kept.load(AudioSource.File(movie.path))
        val (keptPlayer, keptItem) = weakRefsOfTheLoadedSession(kept)

        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        engine.load(AudioSource.File(movie.path))
        engine.start()
        engine.seekTo(300L)
        val (player, item) = weakRefsOfTheLoadedSession(engine)
        engine.release()
        awaitCondition("the teardown") { tearDowns.value == 1 }
        collectAll()

        assertNotNull(keptPlayer.value, "control: a loaded player was collected")
        assertNotNull(keptItem.value, "control: a loaded item was collected")
        assertNull(player.value, "the released session's AVPlayer is still reachable after release and GC")
        assertNull(item.value, "the released session's AVPlayerItem is still reachable after release and GC")
        kept.release()
    }

    /**
     * Same claim for a load that failed and for one cancelled while it waited: neither keeps its player alive.
     */
    @Test
    fun aFailedAndACancelledLoadsPlayersBecomeCollectable() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val parked = AtomicInt(1)
        engine.itemStatusOf = { item: AVPlayerItem ->
            if (parked.value == 1) platform.AVFoundation.AVPlayerItemStatusUnknown else item.status
        }
        val waiting: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the parked load to hold a session") { engine.hasPlayer }
        val (player, item) = weakRefsOfTheLoadedSession(engine)
        waiting.cancel()
        waiting.join()
        awaitCondition("the cancelled load to leave nothing") { !engine.hasPlayer }
        drainMain()
        collectAll()
        assertNull(player.value, "the cancelled load's AVPlayer is still reachable")
        assertNull(item.value, "the cancelled load's AVPlayerItem is still reachable")
    }
}
