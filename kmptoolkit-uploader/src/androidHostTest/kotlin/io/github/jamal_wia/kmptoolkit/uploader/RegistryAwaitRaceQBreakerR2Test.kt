package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit Q round 2 breaker (concurrency-storm): `await` racing register and unregister of equal engines in
 * [UploaderEngineRegistry]. Contracts (KDoc): "Returns the registered engine, waiting up to [timeout] for one to appear",
 * "Registering a second engine replaces the first", "`null` means ... none appeared in time" (so a registration that lands
 * must not time out), and the zero-budget sentence of `await`'s code comment: an engine registered right now is not absent.
 */
class RegistryAwaitRaceQBreakerR2Test {

    private class EqualDecorator(val inner: UploaderEngine) : UploaderEngine by inner {
        override fun equals(other: Any?): Boolean = other is EqualDecorator
        override fun hashCode(): Int = 1
    }

    private val parent: Job = Job()

    @AfterTest
    fun cleanUp() {
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
        parent.cancel()
    }

    private fun newEngine(): UploaderEngine =
        testEngine(TestUploaderStore(), listOf(TestHandler()), CoroutineScope(Dispatchers.Default + Job(parent)))

    @Test
    fun awaitersRacingRegisterUnregisterRegisterOfEqualEnginesNeverTimeOutAndNeverGetAStranger() {
        val real: UploaderEngine = newEngine()
        runBlocking {
            withTimeout(120.seconds) {
                UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
                val a: UploaderEngine = EqualDecorator(real)
                val b: UploaderEngine = EqualDecorator(real)
                val awaiters: List<Deferred<UploaderEngine?>> = List(3) {
                    async(Dispatchers.Default) { UploaderEngineRegistry.await(30.seconds) }
                }
                val writer: Deferred<Unit> = async(Dispatchers.Default) {
                    UploaderEngineRegistry.register(a)
                    UploaderEngineRegistry.unregister(a)
                    UploaderEngineRegistry.register(b)
                }
                writer.await()
                awaiters.map { it.await() }.forEachIndexed { index: Int, answer: UploaderEngine? ->
                    assertNotNull(answer, "awaiter=$index: a registration landed, await must not time out")
                    assertTrue(answer === a || answer === b, "awaiter=$index: a stranger was handed out")
                }
                assertSame(b, UploaderEngineRegistry.current, "the most recent registration is current")
            }
        }
    }

    @Test
    fun aZeroBudgetAwaitFindsARegisteredEngineAndNothingAfterItIsUnregistered() = runBlocking {
        val engine: UploaderEngine = EqualDecorator(newEngine())
        assertNull(UploaderEngineRegistry.await(Duration.ZERO), "control: nothing is registered")
        UploaderEngineRegistry.register(engine)
        assertSame(engine, UploaderEngineRegistry.await(Duration.ZERO), "an engine registered right now is not absent")
        assertSame(engine, UploaderEngineRegistry.await((-1).seconds), "a negative budget still reads a registered engine")
        UploaderEngineRegistry.unregister(engine)
        assertNull(UploaderEngineRegistry.await(Duration.ZERO), "after unregister the slot is empty")
        assertEquals(null, UploaderEngineRegistry.current)
    }

    @Test
    fun theClassifierSlotServesAZeroWaitAndATimedWaitRacingEqualRegistrations() = runBlocking {
        UploadClassifierRegistry.register(EqualClassifierR2(0)) // the slot is process-wide: start from a registration of this test
        withTimeout(60.seconds) {
            val first: (UploadResult) -> SettleResult = EqualClassifierR2(1)
            val second: (UploadResult) -> SettleResult = EqualClassifierR2(2)
            val waiters: List<Deferred<((UploadResult) -> SettleResult)?>> = List(3) {
                async(Dispatchers.Default) { UploadClassifierRegistry.await(10_000L) }
            }
            val writer: Deferred<Unit> = async(Dispatchers.Default) {
                UploadClassifierRegistry.register(first)
                UploadClassifierRegistry.register(second)
            }
            writer.await()
            waiters.map { it.await() }.forEachIndexed { index: Int, got: ((UploadResult) -> SettleResult)? ->
                // The slot is process-wide and never cleared, so a waiter that starts first may be served the previous
                // registration at once; it is never an older one, and never nothing.
                val served: Int = (got as? EqualClassifierR2)?.index ?: -1
                assertTrue(served in 0..2, "waiter=$index: served registration $served, expected one of the last three")
            }
            assertSame(second, UploadClassifierRegistry.await(0L), "the last-registered classify function is served")
        }
    }

    private class EqualClassifierR2(val index: Int) : (UploadResult) -> SettleResult {
        override fun invoke(result: UploadResult): SettleResult = SettleResult.Delivered
        override fun equals(other: Any?): Boolean = other is EqualClassifierR2
        override fun hashCode(): Int = 1
    }
}
