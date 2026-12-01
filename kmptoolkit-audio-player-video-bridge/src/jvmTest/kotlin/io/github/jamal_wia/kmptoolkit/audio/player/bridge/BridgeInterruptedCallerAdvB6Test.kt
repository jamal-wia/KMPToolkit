package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Adversarial round 6, unit B, character lifecycle-chaos (found by hand mutant N11, a survivor of the whole bridge
 * suite: the `ensureActive()` of the asset lookup removed): the thread that is blocked in `runBlocking { load(...) }`
 * is interrupted. `runBlocking` cancels its coroutine with an `InterruptedException` as the cause of the cancellation.
 *
 * Sentences checked: PlaybackEngine.load "honors cancellation and returns promptly after it" and the bridge KDoc "only
 * a real cancellation of the caller stays [a CancellationException]; a loader's own InterruptedException becomes the
 * failure it is": an interrupt that cancelled the CALLER is not the loader's own, so the load ends as a cancellation
 * and the mapper is never asked.
 */
class BridgeInterruptedCallerAdvB6Test {

    @Test
    fun `an interrupted caller thread ends the load as a cancellation and never reaches the mapper`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val mapped = java.util.concurrent.atomic.AtomicInteger()
        val parked = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                entered.countDown()
                // Parks without honouring the interrupt the abandoned lookup receives, so only the caller's side is tested.
                var open = false
                var tries = 0
                while (!open && tries++ < 3) {
                    try {
                        open = gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                    } catch (ignored: InterruptedException) {
                        // keep parking
                    }
                }
                return null
            }
        }
        val engine: PlaybackEngine = bridgeOver(
            ScriptedVideoEngine(),
            classLoader = parked,
            mapFailure = { cause: Throwable -> mapped.incrementAndGet(); Mapped(cause) },
        )
        val outcome = AtomicReference<Result<Unit>?>(null)
        val caller = Thread {
            try {
                runBlocking { outcome.set(runCatching { engine.load(AudioSource.Asset("parked.mp3")) }) }
            } catch (expected: InterruptedException) {
                // runBlocking reports the interrupt after its body has ended
            }
        }
        caller.isDaemon = true
        try {
            caller.start()
            assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
            caller.interrupt()
            caller.join(HANG_BOUND_MS)
            assertFalse(caller.isAlive, "the interrupted caller is still blocked in load")
        } finally {
            gate.countDown()
        }

        val result: Result<Unit>? = outcome.get()
        assertTrue(result != null, "control: the load ended")
        val failure: Throwable? = result.exceptionOrNull()
        assertTrue(failure is CancellationException, "an interrupted caller got $failure instead of its cancellation")
        assertEquals(0, mapped.get(), "the mapper was asked about the caller's own cancellation")
    }
}
