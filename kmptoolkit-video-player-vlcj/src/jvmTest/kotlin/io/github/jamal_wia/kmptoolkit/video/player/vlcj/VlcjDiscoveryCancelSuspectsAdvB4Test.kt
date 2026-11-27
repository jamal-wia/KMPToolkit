package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Round 4, unit B (contract-lawyer): PlaybackEngine / VideoPlaybackEngine "`load` returns promptly when cancelled; work it
 * abandons frees its own resources when it finishes" against the two blocking steps of `VlcjVideoEngine.load` that, unlike
 * the source resolution, are not abandonable: the libvlc discovery and the native open both run in
 * `withContext(Dispatchers.IO)`, which a cancelled caller cannot leave before the block returns.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjDiscoveryCancelSuspectsAdvB4Test {

    private val inline: Executor = Executor { it.run() }

    private fun awaitIgnoringInterrupts(gate: CountDownLatch) {
        var tries = 0
        while (tries++ < 3) {
            try {
                if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                // a blocking native or file system call does not see the interrupt
            }
        }
    }

    private fun cancelledLoadReturns(engine: VlcjVideoEngine, entered: CountDownLatch, gate: CountDownLatch): Boolean {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("a.mp3")) }
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "control: the blocking step was never reached")
            load.cancel()
            return runBlocking { withTimeoutOrNull(RETURN_MS) { load.join(); true } } ?: false
        } finally {
            gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    @Test
    fun `a load cancelled while libvlc is being discovered returns promptly`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { entered.countDown(); awaitIgnoringInterrupts(gate); false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = { _, _ -> ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null) },
        )
        assertTrue(cancelledLoadReturns(engine, entered, gate), "a cancelled load did not return within $RETURN_MS ms while discover() ignored the interrupt")
    }

    @Test
    @Ignore("Known defect, not yet fixed: a cancelled load still waits while the libvlc instance is being created, because disposing the engine would then block on the creation.")
    fun `a load cancelled while the libvlc instance is being created returns promptly`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = { entered.countDown(); awaitIgnoringInterrupts(gate); FakeVlcRuntime() },
            teardown = inline,
            resolve = { _, _ -> ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null) },
        )
        assertTrue(cancelledLoadReturns(engine, entered, gate), "a cancelled load did not return within $RETURN_MS ms while createRuntime() ignored the interrupt")
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val RETURN_MS: Long = 2_000L
    }
}
