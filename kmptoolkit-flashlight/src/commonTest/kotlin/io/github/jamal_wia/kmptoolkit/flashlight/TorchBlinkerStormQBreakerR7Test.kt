package io.github.jamal_wia.kmptoolkit.flashlight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * `TorchBlinker` KDoc: "The last call wins", "stop ends dark", and "neither start nor stop nor a running loop is ever ended
 * by a refused switch". Real threads mix start and stop over a torch that refuses at random.
 */
class TorchBlinkerStormQBreakerR7Test {

    private class RefusingTorch(seed: Int) {
        private val random: MutableStateFlow<Int> = MutableStateFlow(seed)
        val state: MutableStateFlow<Pair<Int, Boolean>> = MutableStateFlow(0 to false)

        fun set(on: Boolean) {
            random.update { value: Int -> value * 1103515245 + 12345 }
            if (on && (random.value ushr 16) % 3 == 0) throw IllegalStateException("refused")
            state.update { (count: Int, _: Boolean) -> count + 1 to on }
        }
    }

    @Test
    fun `mixed starts and stops from many threads end dark with no job left after a final stop`() = runTest {
        for (seed in 1..60) {
            val torch = RefusingTorch(seed)
            val jobs = Job()
            val blinker = TorchBlinker(CoroutineScope(Dispatchers.Default + jobs), torch::set)
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(15.seconds) {
                        List(8) { worker: Int ->
                            launch {
                                val random = Random(seed * 100 + worker)
                                repeat(60) {
                                    if (random.nextBoolean()) {
                                        blinker.start(if (random.nextBoolean()) FlashPattern.Blink else FlashPattern.Attention)
                                    } else {
                                        blinker.stop()
                                    }
                                    if (random.nextInt(4) == 0) yield()
                                }
                            }
                        }.joinAll()
                        blinker.stop()
                        jobs.children.toList().joinAll()
                    }
                }
                assertFalse(blinker.isBlinking, "seed $seed")
                assertFalse(torch.state.value.second, "seed $seed: torch left on")
                assertTrue(torch.state.value.first > 0, "seed $seed: control, the torch was never switched")
            } finally {
                jobs.cancel()
            }
        }
    }

    @Test
    fun `a start after a storm of mixed calls is the one that wins and lights the torch`() = runTest {
        for (seed in 1..60) {
            val jobs = Job()
            val lit: MutableStateFlow<Boolean> = MutableStateFlow(false)
            val blinker = TorchBlinker(CoroutineScope(Dispatchers.Default + jobs)) { on: Boolean -> lit.value = on }
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(15.seconds) {
                        List(8) { worker: Int ->
                            launch {
                                val random = Random(seed * 100 + worker)
                                repeat(40) {
                                    if (random.nextBoolean()) blinker.start(FlashPattern.Blink) else blinker.stop()
                                }
                            }
                        }.joinAll()
                        blinker.start(FlashPattern.Blink)
                        // Every replaced job finishes; only the winning loop stays.
                        while (jobs.children.count() > 1) yield()
                        lit.first { on: Boolean -> on }
                    }
                }
                assertTrue(blinker.isBlinking, "seed $seed")
                assertEquals(1, jobs.children.count(), "seed $seed: only the last loop is left")
            } finally {
                jobs.cancel()
            }
        }
    }
}
