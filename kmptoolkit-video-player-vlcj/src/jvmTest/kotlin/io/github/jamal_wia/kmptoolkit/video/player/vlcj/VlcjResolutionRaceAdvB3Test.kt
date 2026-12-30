package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, against the abandonable source resolution of `VlcjVideoEngine.load`
 * (the engine-owned scope and the one-owner handoff of round 2).
 *
 * Sentences checked: the video contract "Honors cancellation - when the calling coroutine is cancelled ...
 * CancellationException propagates", the temporary asset copy "deleted when the media is unloaded" (ResolvedMedia KDoc:
 * "a file extracted for this media alone"), whichever side lets go of it, and the engine's `release()`/`dispose()`
 * promise that an abandoned resolution does not keep a dropped engine reachable (VlcjVideoEngineCleanerTest).
 */
@OptIn(ToolkitInternalApi::class)
class VlcjResolutionRaceAdvB3Test {

    private val inline: Executor = Executor { it.run() }

    private fun engineWith(resolve: (VideoSource, ClassLoader) -> ResolvedMedia): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = resolve,
        )

    private fun copyMedia(): ResolvedMedia {
        val file = AssetCopies.create(".mp3")
        return ResolvedMedia(file.absolutePath, emptyList(), isLocal = true, temporaryFile = file)
    }

    /**
     * An abandoned, still-stuck resolution does not keep a dropped engine reachable (the resolution captures locals
     * only): the engine is collected while the resolution is parked. Control: the same engine held by a strong
     * reference is not collected.
     */
    @Test
    fun `an engine dropped while an abandoned resolution is stuck is collected`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val reference: WeakReference<VlcjVideoEngine> = startAndAbandon(gate, entered)
        try {
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the resolution never started")
            var cleared = false
            var tries = 0
            val settle = CountDownLatch(1)
            while (!cleared && tries++ < SETTLE_TRIES) {
                System.gc()
                settle.await(10, TimeUnit.MILLISECONDS)
                cleared = reference.get() == null
            }
            assertTrue(cleared, "a stuck abandoned resolution kept the dropped engine reachable")
        } finally {
            gate.countDown()
        }
        val held: VlcjVideoEngine = engineWith { _, _ -> copyMedia() }
        val control: WeakReference<VlcjVideoEngine> = WeakReference(held)
        System.gc()
        assertTrue(control.get() != null, "control: a held engine must not be collected")
        held.dispose()
    }

    private fun startAndAbandon(gate: CountDownLatch, entered: CountDownLatch): WeakReference<VlcjVideoEngine> {
        val engine: VlcjVideoEngine = engineWith { _, _ ->
            entered.countDown()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // ignores interrupts
                }
            }
            copyMedia()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("abandoned")) }
        assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the resolution never started")
        load.cancel()
        runBlocking { withTimeoutOrNull(BOUND_MS) { runCatching { load.await() } } }
        scope.cancel()
        return WeakReference(engine)
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val SETTLE_TRIES: Int = 1_000
    }
}
