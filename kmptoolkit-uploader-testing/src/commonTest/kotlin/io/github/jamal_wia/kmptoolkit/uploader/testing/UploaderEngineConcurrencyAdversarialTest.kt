package io.github.jamal_wia.kmptoolkit.uploader.testing

import io.github.jamal_wia.kmptoolkit.uploader.AttemptContext
import io.github.jamal_wia.kmptoolkit.uploader.AttemptResult
import io.github.jamal_wia.kmptoolkit.uploader.GiveUpPolicy
import io.github.jamal_wia.kmptoolkit.uploader.RetryPolicy
import io.github.jamal_wia.kmptoolkit.uploader.SettleResult
import io.github.jamal_wia.kmptoolkit.uploader.UploadGateway
import io.github.jamal_wia.kmptoolkit.uploader.UploadHandler
import io.github.jamal_wia.kmptoolkit.uploader.UploadPreparation
import io.github.jamal_wia.kmptoolkit.uploader.UploadRequest
import io.github.jamal_wia.kmptoolkit.uploader.UploadResult
import io.github.jamal_wia.kmptoolkit.uploader.UploadTransport
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngine
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngineRegistry
import io.github.jamal_wia.kmptoolkit.uploader.UploaderHandler
import io.github.jamal_wia.kmptoolkit.uploader.UploaderItem
import io.github.jamal_wia.kmptoolkit.uploader.UploadField
import io.github.jamal_wia.kmptoolkit.uploader.createUploaderEngine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Many callers on real threads against the real engine over [InMemoryUploaderStore]: deliveries, outcome reports,
 * preparations and awaitDrained calls made at once, and a delete that fails after a delivered effect.
 *
 * Hazard: several features enqueue, settle and cancel at once on `Dispatchers.Default`. Every double in
 * here is thread-safe on its own; the engine and the store are the only things under test.
 */
@OptIn(ExperimentalAtomicApi::class)
class UploaderEngineConcurrencyAdversarialTest {

    @AfterTest
    fun clearRegistry() {
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
    }

    // --- doubles ---------------------------------------------------------------------------------

    private class EventLog {
        private val state: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        fun add(event: String) {
            state.update { it + event }
        }

        val all: List<String> get() = state.value
    }

    private class ConcurrentTransport : UploadTransport {
        val log = EventLog()
        override val leaseMillis: Long = 60_000L
        override fun launch(itemId: String, request: UploadRequest) {
            log.add("launch:$itemId")
        }

        override fun launch(itemId: String, isRehandOff: Boolean, request: UploadRequest) {
            log.add("launch:$itemId")
        }

        override fun cancel(itemId: String) {
            log.add("cancel:$itemId")
        }
    }

    private object OneSecondPolicy : RetryPolicy {
        override val maxDelayMillis: Long = 1_000L
        override val giveUp: GiveUpPolicy = GiveUpPolicy.Never
        override fun backoffMillis(attempts: Int): Long = 1_000L
    }

    private class UploadingHandler(transport: UploadTransport) : UploadHandler<String>(transport) {
        override val type: String = "adv.upload"
        override val retryPolicy: RetryPolicy = OneSecondPolicy
        val delivered: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        val settled = AtomicInt(0)
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun prepareUpload(context: AttemptContext, payload: String): UploadPreparation =
            UploadPreparation.Proceed(UploadRequest("https://example.invalid/u", fields = listOf(UploadField.Text("a", payload))))

        override suspend fun onDelivered(payload: String) {
            delivered.update { it + payload }
        }

        override suspend fun onSettled(payload: String, attempts: Int, result: SettleResult) {
            settled.fetchAndIncrement()
        }
    }

    private class CountingHandler : UploaderHandler<String> {
        override val type: String = "adv.plain"
        override val retryPolicy: RetryPolicy = OneSecondPolicy
        val executed: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun execute(context: AttemptContext, payload: String): AttemptResult {
            executed.update { it + payload }
            return AttemptResult.Success
        }
    }

    private fun realScope(job: Job = Job()): CoroutineScope = CoroutineScope(Dispatchers.Default + job)

    /** Runs [body] on real threads, failing after [seconds] of real time. */
    private fun realTest(seconds: Int = 60, body: suspend CoroutineScope.() -> Unit) = runTest(timeout = (seconds + 10).seconds) {
        withContext(Dispatchers.Default) { withTimeout(seconds.seconds) { body() } }
    }

    /** Releases [count] callers at the same instant and collects their results. */
    private suspend fun <T> CoroutineScope.together(count: Int, call: suspend (Int) -> T): List<T> {
        val start = CompletableDeferred<Unit>()
        val callers: List<Deferred<T>> = List(count) { index ->
            async { start.await(); call(index) }
        }
        start.complete(Unit)
        return callers.awaitAll()
    }

    private suspend fun awaitCondition(what: String, condition: () -> Boolean) {
        withTimeout(15.seconds) { while (!condition()) delay(5) }
    }

    // --- tests -----------------------------------------------------------------------------------

    @Test
    fun `sixty-four uploads completed at once are each delivered exactly once and the queue empties`() = realTest {
        val store = InMemoryUploaderStore()
        val transport = ConcurrentTransport()
        val handler = UploadingHandler(transport)
        val engine: UploaderEngine = createUploaderEngine(store, listOf(handler), realScope())
        UploaderEngineRegistry.register(engine)
        val ids: List<String> = List(64) { assertNotNull(engine.enqueue(handler, "p$it")) }
        engine.drain()
        assertEquals(64, transport.log.all.count { it.startsWith("launch:") })

        val results: List<Boolean> = together(64) { UploadGateway.complete(ids[it], UploadResult.Completed(200)) }

        assertTrue(results.all { it })
        assertEquals((0 until 64).map { "p$it" }.sorted(), handler.delivered.value.sorted())
        assertEquals(64, handler.settled.load())
        assertEquals(emptyList(), store.snapshot())
        engine.close()
    }

    @Test
    fun `a hundred threads awaiting the registry all resume on one registration`() = realTest {
        val engine: UploaderEngine = createUploaderEngine(InMemoryUploaderStore(), listOf(CountingHandler()), realScope())
        val waiters: List<Deferred<UploaderEngine?>> = List(100) { async { UploaderEngineRegistry.await(20.seconds) } }
        delay(50)

        UploaderEngineRegistry.register(engine)

        waiters.awaitAll().forEach { assertTrue(it === engine, "a waiter resumed with the wrong engine or none") }
        engine.close()
    }

    @Test
    fun `sixteen concurrent awaitDrained calls all see the queue empty`() = realTest {
        val store = InMemoryUploaderStore()
        val handler = CountingHandler()
        val engine: UploaderEngine = createUploaderEngine(store, listOf(handler), realScope())
        repeat(50) { engine.enqueue(handler, "p$it") }
        engine.start()

        val results: List<Boolean> = together(16) { engine.awaitDrained(15.seconds) }

        assertTrue(results.all { it }, "an awaitDrained caller timed out while the queue emptied: $results")
        assertEquals(50, handler.executed.value.size)
        engine.close()
    }

    @Test
    fun `sixteen duplicate outcome reports for one upload settle it and leave the queue empty`() = realTest {
        val store = InMemoryUploaderStore()
        val handler = UploadingHandler(ConcurrentTransport())
        val engine: UploaderEngine = createUploaderEngine(store, listOf(handler), realScope())
        UploaderEngineRegistry.register(engine)
        val id: String = assertNotNull(engine.enqueue(handler, "p"))
        engine.drain()

        val results: List<Boolean> = together(16) { UploadGateway.complete(id, UploadResult.Completed(200)) }

        assertTrue(results.all { it })
        assertEquals(emptyList(), store.snapshot(), "the item stayed")
        assertTrue(handler.delivered.value.size in 1..16)
        assertEquals(handler.delivered.value.size, handler.settled.load(), "a delivery without its settled hook")
        UploaderEngineRegistry.unregister(engine)
        engine.close()
    }

    @Test
    fun `thirty-two concurrent upload preparations for one in-flight item change nothing`() = realTest {
        val store = InMemoryUploaderStore()
        val handler = UploadingHandler(ConcurrentTransport())
        val engine: UploaderEngine = createUploaderEngine(store, listOf(handler), realScope())
        UploaderEngineRegistry.register(engine)
        val id: String = assertNotNull(engine.enqueue(handler, "p"))
        engine.drain()
        val before: UploaderItem = assertNotNull(store.snapshot().single())

        val attempts: List<io.github.jamal_wia.kmptoolkit.uploader.UploadAttempt> =
            together(32) { UploadGateway.prepareAttempt(id) }

        assertTrue(attempts.all { it is io.github.jamal_wia.kmptoolkit.uploader.UploadAttempt.Ready }, "a preparation was refused: $attempts")
        assertEquals(before, store.snapshot().single(), "a preparation changed the row")
        engine.close()
    }

    @Test
    fun `a failing delete after a delivered effect is retried without repeating the effect and never spins`() = realTest {
        val inner = InMemoryUploaderStore()
        val failures = AtomicInt(0)
        val store = object : io.github.jamal_wia.kmptoolkit.uploader.spi.UploaderStore by inner {
            override suspend fun deleteById(id: String) {
                if (failures.fetchAndIncrement() == 0) throw IllegalStateException("disk full")
                inner.deleteById(id)
            }
        }
        val handler = CountingHandler()
        val engine: UploaderEngine = createUploaderEngine(store, listOf(handler), realScope())
        engine.enqueue(handler, "p")
        engine.start()

        delay(30)
        assertTrue(handler.executed.value.size <= 2, "the effect ran ${handler.executed.value.size} times in 30 ms: a tight loop")
        withTimeout(10.seconds) { while (inner.snapshot().isNotEmpty()) delay(10) }

        assertEquals(1, handler.executed.value.size, "a delivered effect was executed again after its delete failed")
        engine.close()
    }
}
