package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVAssetResourceLoader
import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol
import platform.AVFoundation.AVAssetResourceLoadingRequest
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.resourceLoader
import platform.Foundation.NSHashTable
import platform.Foundation.NSURL
import platform.darwin.NSObject
import platform.darwin.dispatch_get_main_queue

/**
 * Unit I, round 3 (resource-starvation): a load that never completes is cancelled or released.
 * docs/kmptoolkit-audio-player/05-platform-notes.md (iOS): "A load that fails or is cancelled releases its `AVPlayer`,
 * item and end-of-item observer at once" and "A `release()` or `unload()` during a load ends it at once and frees the
 * `AVPlayer`". The never-completing source is in process: an asset of a scheme only this test serves, whose resource
 * loader accepts every request and answers none, so the load is parked until the engine ends it, with no network. A
 * source that never answers never ends by itself: only the engine ending the asset's loading frees the player and item
 * (without `cancelLoading` in the teardown every one of them stays alive; AVFoundation does not tell the loader about
 * that cancellation, so the objects themselves are the signal). The native
 * liveness of the abandoned objects is counted with Objective-C zeroing weak tables (control: a session that is still
 * loading is counted alive).
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineParkedLoadLeakAdvI3Test {

    private val players: NSHashTable = NSHashTable.weakObjectsHashTable()
    private val items: NSHashTable = NSHashTable.weakObjectsHashTable()

    /** Takes every loading request of its asset and never answers it. */
    private class ParkingLoader : NSObject(), AVAssetResourceLoaderDelegateProtocol {
        val asked: AtomicInt = AtomicInt(0)

        override fun resourceLoader(
            resourceLoader: AVAssetResourceLoader,
            shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest,
        ): Boolean {
            asked.addAndGet(1)
            return true
        }
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    /** An engine whose every item loads through [loader], which the test keeps alive (AVFoundation holds it weakly). */
    private fun parkedEngine(loader: ParkingLoader): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.itemOf = { url: NSURL ->
            val asset = AVURLAsset(uRL = url, options = null)
            asset.resourceLoader.setDelegate(loader, dispatch_get_main_queue())
            AVPlayerItem(asset = asset)
        }
        return engine
    }

    private suspend fun track(engine: AvPlayerEngine) {
        withContext(Dispatchers.Main) {
            players.addObject(checkNotNull(engine.loadedPlayer))
            items.addObject(checkNotNull(engine.loadedItem))
        }
    }

    private suspend fun CoroutineScope.abandonOne(engine: AvPlayerEngine, loader: ParkingLoader, byRelease: Boolean) {
        val askedBefore: Int = loader.asked.value
        val load: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.Remote(PARKED)) } }
        awaitCondition("the parked load asks for its bytes") { engine.hasPlayer && loader.asked.value > askedBefore }
        track(engine)
        if (byRelease) {
            withContext(Dispatchers.Default) { engine.release() }
        } else {
            load.cancel()
        }
        load.join()
        awaitCondition("nothing loaded after the abandoned load") { !engine.hasPlayer }
    }

    /**
     * 12 abandoned loads (cancelled and released alternately), each while its source is being asked for its bytes: no
     * abandoned player or item stays alive.
     */
    @Test
    fun abandonedParkedLoadsFreeTheirPlayerAndItem() = runPumpedLong {
        val loader = ParkingLoader()
        val engine: AvPlayerEngine = parkedEngine(loader)
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }

        // Control: the session of a load that is still waiting is alive, and the tables see it.
        val controlLoader = ParkingLoader()
        val control: AvPlayerEngine = parkedEngine(controlLoader)
        val controlLoad: Deferred<Result<Unit>> = async { runCatching { control.load(AudioSource.Remote(PARKED)) } }
        awaitCondition("the control load asks for its bytes") { control.hasPlayer && controlLoader.asked.value > 0 }
        track(control)

        repeat(ABANDONED) { index: Int -> abandonOne(engine, loader, byRelease = index % 2 == 1) }
        awaitCondition("every abandoned session torn down") { tearDowns.value >= ABANDONED }
        drainMain()
        var alivePlayers = -1
        var aliveItems = -1
        collectGarbageUntil {
            alivePlayers = liveObjects(players)
            aliveItems = liveObjects(items)
            alivePlayers == 1 && aliveItems == 1
        }
        assertEquals(1, alivePlayers, "native AVPlayers alive after $ABANDONED abandoned parked loads: only the control may live")
        assertEquals(1, aliveItems, "native AVPlayerItems alive after $ABANDONED abandoned parked loads: only the control may live")
        controlLoad.cancel()
        control.release()
    }

    private companion object {
        const val ABANDONED: Int = 12
        const val PARKED: String = "kmptoolkit-parked://test/never.m4a"
    }
}
