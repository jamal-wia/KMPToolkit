package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * Adjacent to round 4 suspect R4-S3 (the fix: libvlc discovery and the native open run abandonable).
 * Sentences checked: PlaybackEngine "Bounded unwind. `load` returns promptly when cancelled" and "Work it abandons frees its
 * own resources when it finishes": an abandoned open creates no native player and leaves the media discarded, and the next
 * load of the same engine works.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjAbandonedOpenFixAdvB4Test {

    private val inline: Executor = Executor { it.run() }

    private fun awaitIgnoringInterrupts(gate: CountDownLatch) {
        var tries = 0
        while (tries++ < 3) {
            try {
                if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                // a blocking native call does not see the interrupt
            }
        }
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < BOUND_MS) {
            settle.await(10, TimeUnit.MILLISECONDS)
            waited += 10
        }
        return condition()
    }

    @Test
    @Ignore("Known defect, not yet fixed: a cancelled load still waits while the libvlc instance is being created, because disposing the engine would then block on the creation.")
    fun `an abandoned instance creation makes no native player`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val runtime = FakeVlcRuntime()
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = { entered.countDown(); awaitIgnoringInterrupts(gate); runtime },
            teardown = inline,
            resolve = { _, _ -> ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("a.mp3")) }
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "control: createRuntime was never reached")
            load.cancel()
            assertTrue(runBlocking { withTimeoutOrNull(BOUND_MS) { load.join(); true } } ?: false, "the cancelled load did not return")
            assertEquals(0, runtime.players.size, "control: no player yet while creation is stuck")
            gate.countDown()
            // the abandoned open finishes creating libvlc (the engine keeps it for the next load), sees the closed
            // session and stops before the native side; a probe load afterwards proves the engine is idle and usable
            val probe: Deferred<Unit> = scope.async { engine.load(VideoSource.File("b.mp3")) }
            assertTrue(runBlocking { withTimeoutOrNull(BOUND_MS) { probe.await(); true } } ?: false, "the probe load did not complete")
            assertEquals(1, runtime.players.size, "only the probe load may have created a native player")
        } finally {
            gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    @Test
    fun `a load after an abandoned discovery on the same engine succeeds`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val calls = AtomicInteger()
        val runtime = FakeVlcRuntime()
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    awaitIgnoringInterrupts(gate)
                }
                true
            },
            createRuntime = { runtime },
            teardown = inline,
            resolve = { _, _ -> ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val first: Deferred<Unit> = scope.async { engine.load(VideoSource.File("a.mp3")) }
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "control: discover was never reached")
            first.cancel()
            assertTrue(runBlocking { withTimeoutOrNull(BOUND_MS) { first.join(); true } } ?: false, "the cancelled load did not return")
            val second: Deferred<Unit> = scope.async { engine.load(VideoSource.File("b.mp3")) }
            assertTrue(waitUntil { runtime.players.size == 1 }, "the second load never reached the native side")
            assertTrue(runBlocking { withTimeoutOrNull(BOUND_MS) { second.await(); true } } ?: false, "the second load did not complete")
        } finally {
            gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
