package io.github.jamal_wia.kmptoolkit.uploader

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Unit Q round 2 breaker (concurrency-storm): `register` racing the engine's own `close`, with the two calls released by a
 * spin barrier so they meet within a few instructions. Contract (KDoc of [UploaderEngineRegistry.register]): "one closed while
 * this call runs is removed again before it can be found, so registration racing a teardown never leaves a closed engine in
 * the slot". The assertion is always true on correct code; a registry that drops the re-check after the store leaves a closed
 * engine behind whenever close lands between the check and the store (found by stress, not by a seam).
 */
class RegistryTeardownStressQBreakerR2Test {

    private val parent: Job = Job()

    @AfterTest
    fun cleanUp() {
        parent.cancel()
    }

    private fun heldBySlot(): UploaderEngine? {
        val field = UploaderEngineRegistry::class.java.getDeclaredField("slot")
        field.isAccessible = true
        val holder: Any = (field.get(null) as MutableStateFlow<*>).value ?: return null
        val engine = holder.javaClass.getDeclaredField("engine").apply { isAccessible = true }
        return engine.get(holder) as UploaderEngine
    }

    @Test
    fun aRegisterMeetingTheEnginesCloseWithinInstructionsNeverLeavesTheClosedEngineBehind() {
        val rounds: Int = 1_500
        var leaked: Int = 0
        val first: StringBuilder = StringBuilder()
        repeat(rounds) { round: Int ->
            UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
            heldBySlot()?.let { UploaderEngineRegistry.unregister(it) }
            val engine: UploaderEngine = testEngine(TestUploaderStore(), listOf(TestHandler()), CoroutineScope(Dispatchers.Default + Job(parent)))
            val go: AtomicBoolean = AtomicBoolean(false)
            val registrar: Thread = Thread {
                while (!go.get()) Thread.onSpinWait()
                UploaderEngineRegistry.register(engine)
            }
            val closer: Thread = Thread {
                while (!go.get()) Thread.onSpinWait()
                engine.close()
            }
            registrar.start()
            closer.start()
            go.set(true)
            registrar.join(30_000)
            closer.join(30_000)
            assertTrue(!registrar.isAlive && !closer.isAlive, "round $round: both threads end")
            if (heldBySlot() != null) {
                leaked++
                if (first.isEmpty()) first.append("round $round")
            }
        }
        assertTrue(leaked == 0, "a closed engine was left in the slot in $leaked of $rounds rounds (first: $first)")
        assertNull(heldBySlot())
    }
}
