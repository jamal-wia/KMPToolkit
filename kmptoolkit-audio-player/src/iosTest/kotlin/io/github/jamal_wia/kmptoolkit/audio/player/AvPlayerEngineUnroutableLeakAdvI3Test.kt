// SUSPECT r3-S2. Copy to <worktree>/kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/AvPlayerEngineUnroutableLeakAdvI3Test.kt and run:
// ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player:iosSimulatorArm64Test --rerun --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineUnroutableLeakAdvI3Test'
// Green with the one-line hand mutant in AvPlayerEngine.tearDown: (released.item.asset as? AVURLAsset)?.cancelLoading() after cancelPendingSeeks (imports AVURLAsset, asset, cancelLoading).
// Needs runPumpedLong from AvPlayerEngineAdvI3Support.kt (committed) and awaitCondition/newEngine from IosEngineTestSupport.kt.
package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import platform.Foundation.NSHashTable

/**
 * Unit I, round 3 (resource-starvation): a load that never completes (an unroutable `Remote`, the simulator's stand-in for
 * a stalled stream) is cancelled or released. docs/kmptoolkit-audio-player/05-platform-notes.md (iOS): "A load that fails or
 * is cancelled releases its `AVPlayer`, item and end-of-item observer at once" and "A `release()` or `unload()` during a
 * load ends it at once and frees the `AVPlayer`". The native liveness of the abandoned objects is counted with Objective-C
 * zeroing weak tables (control: a session that is still loading is counted alive).
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, NativeRuntimeApi::class)
class AvPlayerEngineUnroutableLeakAdvI3Test {

    private val players: NSHashTable = NSHashTable.weakObjectsHashTable()
    private val items: NSHashTable = NSHashTable.weakObjectsHashTable()

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private suspend fun CoroutineScope.abandonOne(engine: AvPlayerEngine, byRelease: Boolean) {
        val load: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.Remote(UNROUTABLE)) } }
        awaitCondition("the unroutable load holds its session") { engine.hasPlayer }
        withContext(Dispatchers.Main) {
            players.addObject(checkNotNull(engine.loadedPlayer))
            items.addObject(checkNotNull(engine.loadedItem))
        }
        if (byRelease) {
            withContext(Dispatchers.Default) { engine.release() }
        } else {
            load.cancel()
        }
        load.join()
        awaitCondition("nothing loaded after the abandoned load") { !engine.hasPlayer }
    }

    /** 12 abandoned loads (cancelled and released alternately): after the teardowns no abandoned player or item may be alive. */
    @Test
    fun abandonedUnroutableLoadsFreeTheirPlayerAndItem() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }

        // Control: the session of a load that is still waiting is alive, and the table sees it.
        val control: AvPlayerEngine = newEngine()
        val controlLoad: Deferred<Result<Unit>> = async { runCatching { control.load(AudioSource.Remote(UNROUTABLE)) } }
        awaitCondition("the control load holds its session") { control.hasPlayer }
        withContext(Dispatchers.Main) {
            players.addObject(checkNotNull(control.loadedPlayer))
            items.addObject(checkNotNull(control.loadedItem))
        }

        repeat(ABANDONED) { index: Int -> abandonOne(engine, byRelease = index % 2 == 1) }
        awaitCondition("every abandoned session torn down") { tearDowns.value >= ABANDONED }
        drainMain()
        var alivePlayers = -1
        var aliveItems = -1
        // A bounded poll of an observed native count (15 s): the claim is "at once", not "eventually".
        try {
            kotlinx.coroutines.withTimeout(FREE_BOUND_MS) {
                while (!(alivePlayers == 1 && aliveItems == 1)) {
                    GC.collect()
                    drainMain()
                    alivePlayers = players.allObjects.size
                    aliveItems = items.allObjects.size
                    kotlinx.coroutines.delay(100)
                }
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            // fall through to the assertions below, which carry the counts
        }
        assertEquals(1, alivePlayers, "native AVPlayers alive ${FREE_BOUND_MS / 1000} s after $ABANDONED abandoned unroutable loads: only the control may live")
        assertEquals(1, aliveItems, "native AVPlayerItems alive ${FREE_BOUND_MS / 1000} s after $ABANDONED abandoned unroutable loads: only the control may live")
        controlLoad.cancel()
        control.release()
    }

    private companion object {
        const val ABANDONED: Int = 12
        const val FREE_BOUND_MS: Long = 15_000L
        const val UNROUTABLE: String = "http://10.255.255.1/never.m4a"
    }
}
