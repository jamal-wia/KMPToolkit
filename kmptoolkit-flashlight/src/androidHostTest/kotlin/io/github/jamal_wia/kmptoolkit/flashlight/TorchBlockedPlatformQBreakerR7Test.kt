package io.github.jamal_wia.kmptoolkit.flashlight

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * `Flashlight` contract: "start returns immediately" and "every implementation leaves it OFF once stop runs", also while
 * the platform call of the running loop is stuck and many replacements pile up behind it.
 */
class TorchBlockedPlatformQBreakerR7Test {

    @Test
    fun `thousands of starts behind a stuck switch return at once and unwind to a dark torch`() = runBlocking {
        val entered: CompletableDeferred<Unit> = CompletableDeferred()
        val unstick: CompletableDeferred<Unit> = CompletableDeferred()
        val blockedOnce: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val switches: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        val jobs = Job()
        val blinker = TorchBlinker(CoroutineScope(Dispatchers.Default + jobs)) { on: Boolean ->
            if (on && blockedOnce.compareAndSet(false, true)) {
                entered.complete(Unit)
                runBlocking { withTimeout(30.seconds) { unstick.await() } }
            }
            switches.update { list: List<Boolean> -> list + on }
        }
        try {
            withTimeout(30.seconds) {
                blinker.start(FlashPattern.Blink)
                entered.await()
                // Control: the loop really is stuck inside the platform call.
                assertTrue(switches.value.isEmpty())
                withContext(Dispatchers.IO) { repeat(20_000) { blinker.start(FlashPattern.Attention) } }
                assertTrue(switches.value.isEmpty(), "a replacement switched the torch while its predecessor was stuck")
                assertTrue(jobs.children.count() > 10_000, "control: the replacements are queued behind the stuck switch")
                blinker.stop()
                unstick.complete(Unit)
                jobs.children.toList().joinAll()
            }
            assertFalse(blinker.isBlinking)
            assertEquals(false, switches.value.last())
            assertEquals(1, switches.value.count { on: Boolean -> on }, "no cancelled replacement lit the torch")
            assertEquals(0, jobs.children.count())
        } finally {
            jobs.cancel()
        }
    }
}
