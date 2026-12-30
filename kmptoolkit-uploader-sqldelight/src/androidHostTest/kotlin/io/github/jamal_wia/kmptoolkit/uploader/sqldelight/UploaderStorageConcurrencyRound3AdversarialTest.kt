package io.github.jamal_wia.kmptoolkit.uploader.sqldelight

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.uploader.AttemptContext
import io.github.jamal_wia.kmptoolkit.uploader.AttemptResult
import io.github.jamal_wia.kmptoolkit.uploader.GiveUpPolicy
import io.github.jamal_wia.kmptoolkit.uploader.RetryPolicy
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngine
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngineRegistry
import io.github.jamal_wia.kmptoolkit.uploader.UploaderHandler
import io.github.jamal_wia.kmptoolkit.uploader.createUploaderEngine
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
import org.junit.runner.RunWith

/**
 * Round 3 (concurrency) over a real SQLite file: concurrent opens, closes and healing of one file, and
 * values and sizes a row has to survive.
 */
@RunWith(AndroidJUnit4::class)
class UploaderStorageConcurrencyRound3AdversarialTest {
    private val storages: MutableList<UploaderStorage> = mutableListOf()
    private val engines: MutableList<UploaderEngine> = mutableListOf()
    private val jobs: MutableList<Job> = mutableListOf()
    private val files: MutableList<String> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
        engines.forEach { it.close() }
        jobs.forEach { it.cancel() }
        storages.forEach { runCatching { it.close() } }
        files.forEach { application().deleteDatabase(uploaderDatabaseFileName(it)) }
    }

    private object QuickPolicy : RetryPolicy {
        override val maxDelayMillis: Long = 50L
        override val giveUp: GiveUpPolicy = GiveUpPolicy.Never
        override fun backoffMillis(attempts: Int): Long = 20L
    }

    private class PlainHandler : UploaderHandler<String> {
        override val type: String = "adv.sql.plain"
        override val retryPolicy: RetryPolicy = QuickPolicy
        val executed: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun execute(context: AttemptContext, payload: String): AttemptResult {
            executed.update { it + payload }
            return AttemptResult.Success
        }
    }

    private fun open(): UploaderStorage {
        // timing-hygiene-ignore: TH3 name a unique database file name, not a scenario choice
        val name = "adv.a1r3.${Random.nextLong(0L, Long.MAX_VALUE)}"
        files += name
        return createUploaderStorage(application(), UploaderDatabaseConfig(name)).also { storages += it }
    }

    private fun engineOver(storage: UploaderStorage, handler: UploaderHandler<*>): UploaderEngine {
        val job = Job().also { jobs += it }
        return createUploaderEngine(
            store = storage.store,
            handlers = listOf(handler),
            scope = CoroutineScope(Dispatchers.Default + job),
            transactionRunner = storage.transactionRunner,
        ).also { engines += it }
    }

    private fun realTest(seconds: Int = 90, body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = (seconds + 10).seconds) { withContext(Dispatchers.Default) { withTimeout(seconds.seconds) { body() } } }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(20.seconds) { while (!condition()) delay(5) }
    }

    private fun dbThreads(): Int = Thread.getAllStackTraces().keys.count { it.name == "kmptoolkit-uploader-db" && it.isAlive }

    @Test
    fun `eight threads opening a fresh database file at the same moment all end up with a working storage`() = realTest {
        // timing-hygiene-ignore: TH3 name a unique database file name, not a scenario choice
        val name = "adv.a1r3.open.${Random.nextLong(0L, Long.MAX_VALUE)}"
        files += name
        val start = CompletableDeferred<Unit>()
        val openers: List<Deferred<Result<UploaderStorage>>> = List(8) {
            async {
                start.await()
                runCatching { createUploaderStorage(application(), UploaderDatabaseConfig(name)) }
            }
        }
        start.complete(Unit)
        val results: List<Result<UploaderStorage>> = openers.awaitAll()
        results.forEach { r -> r.getOrNull()?.let { storages += it } }

        val failures: List<String> = results.mapNotNull { it.exceptionOrNull()?.let { e -> "${e::class.simpleName}: ${e.message}" } }
        assertEquals(emptyList(), failures, "concurrent first opens of one file must all succeed")
        val handler = PlainHandler()
        results.map { it.getOrThrow() }.forEachIndexed { index, storage ->
            val engine: UploaderEngine = engineOver(storage, handler)
            assertNotNull(engine.enqueue(handler, "o$index"))
        }
        assertEquals(8, storages.first().store.getAllActive().size)
    }

    @Test
    fun `payload unique key and tag come back from SQLite exactly as written`() = realTest {
        val storage: UploaderStorage = open()
        val handler = PlainHandler()
        val engine: UploaderEngine = engineOver(storage, handler)
        val awkward: List<String> = listOf(
            "nul\u0000inside",
            "emoji \uD83D\uDE00 pair",
            "quote ' and \" and % and _ and \\",
            "line\r\nbreak\ttab",
        )
        awkward.forEachIndexed { index, text ->
            val id: String = assertNotNull(engine.enqueue(handler, text, uniqueKey = "u:$text", tag = "g:$text"), "case $index")
            val row = assertNotNull(storage.store.getById(id), "case $index")
            assertEquals(text, row.payload, "payload of case $index changed in storage")
            assertEquals("u:$text", row.uniqueKey, "unique key of case $index changed in storage")
            assertEquals("g:$text", row.tag, "tag of case $index changed in storage")
        }
        // The identity lookup must find the row it just wrote.
        awkward.forEachIndexed { index, text ->
            assertNull(engine.enqueue(handler, "again", uniqueKey = "u:$text"), "case $index: KEEP did not find its own key")
        }
    }

    @Test
    fun `eight threads closing one storage at once all return and release the database thread`() = realTest {
        val storage: UploaderStorage = open()
        val handler = PlainHandler()
        val engine: UploaderEngine = engineOver(storage, handler)
        engine.enqueue(handler, "p")
        engine.close()
        val before: Int = dbThreads()
        assertTrue(before >= 1)
        val start = CompletableDeferred<Unit>()
        val closers: List<Deferred<Result<Unit>>> = List(8) { async { start.await(); runCatching { storage.close() } } }
        start.complete(Unit)
        val results: List<Result<Unit>> = closers.awaitAll()

        assertEquals(emptyList(), results.mapNotNull { it.exceptionOrNull()?.toString() })
        awaitCondition { dbThreads() < before }
    }

    @Test
    fun `four threads healing the same corrupt file at once leave no acknowledged write lost`() = realTest {
        // timing-hygiene-ignore: TH3 name a unique database file name, not a scenario choice
        val name = "adv.a1r3.heal.${Random.nextLong(0L, Long.MAX_VALUE)}"
        files += name
        val file = application().getDatabasePath(uploaderDatabaseFileName(name)).also { it.parentFile?.mkdirs() }
        file.writeBytes(ByteArray(8_192) { (it * 7).toByte() })
        val config = UploaderDatabaseConfig(name, recreateOnCorruption = true)
        val start = CompletableDeferred<Unit>()
        val handler = PlainHandler()
        val workers: List<Deferred<Result<String?>>> = List(4) { w ->
            async {
                start.await()
                runCatching {
                    val storage: UploaderStorage = createUploaderStorage(application(), config).also { storages += it }
                    val engine: UploaderEngine = engineOver(storage, handler)
                    engine.enqueue(handler, "w$w")
                }
            }
        }
        start.complete(Unit)
        val results: List<Result<String?>> = workers.awaitAll()
        val acknowledged: List<String> = results.mapNotNull { it.getOrNull() }
        assertTrue(
            acknowledged.isNotEmpty(),
            "no opener succeeded: ${results.map { it.exceptionOrNull()?.toString() }}",
        )

        val reader: UploaderStorage = createUploaderStorage(application(), UploaderDatabaseConfig(name)).also { storages += it }
        val rows: List<String> = reader.store.getAllActive().map { it.id }
        assertEquals(
            emptyList(),
            acknowledged.filter { it !in rows },
            "enqueues acknowledged to their callers are not in the file",
        )
    }

    // --- fixer round 3 ---

    @Test
    fun `a failure whose message is three megabytes cannot poison the queue for every later read`() = realTest {
        val storage: UploaderStorage = open()
        val handler = BigErrorHandler(3_000_000)
        val engine: UploaderEngine = engineOver(storage, handler)
        assertNotNull(engine.enqueue(handler, "p"))
        engine.drain()

        val readable: Result<Int> = runCatching { storage.store.getAllActive().size }

        assertTrue(readable.isSuccess, "the queue can no longer be read after one failed attempt: ${readable.exceptionOrNull()}")
        assertEquals(1, readable.getOrNull())
    }

    private class BigErrorHandler(private val size: Int) : UploaderHandler<String> {
        override val type: String = "adv.sql.bigerror"
        override val retryPolicy: RetryPolicy = QuickPolicy
        val executed: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun execute(context: AttemptContext, payload: String): AttemptResult {
            executed.update { it + 1 }
            return if (executed.value == 1) AttemptResult.Retry(IllegalStateException("e".repeat(size))) else AttemptResult.Success
        }
    }

    // --- fixer round 3, group 7 ---

    @Test
    fun `one oversized payload does not make the whole queue unreadable for every other item`() = realTest {
        val storage: UploaderStorage = open()
        val handler = PlainHandler()
        val engine: UploaderEngine = engineOver(storage, handler)
        val outcome: Result<String?> = runCatching { engine.enqueue(handler, "x".repeat(3_000_000)) }
        // Either answer is honest: refuse at the door, or accept and keep the queue usable.
        val refused: Boolean = outcome.isFailure
        engine.enqueue(handler, "normal")

        val readable: Result<Int> = runCatching { storage.store.getAllActive().size }
        engine.start()
        runCatching { engine.awaitDrained(5.seconds) }

        assertTrue(
            refused || ("normal" in handler.executed.value),
            "an accepted 3 MB payload made the queue unreadable (${readable.exceptionOrNull()?.cause?.message}); " +
                "the normal item never ran and cannot even be withdrawn",
        )
    }

    @Test
    fun `an enqueue on a closed storage fails with an error the caller can tell from its own cancellation`() = realTest {
        val storage: UploaderStorage = open()
        val handler = PlainHandler()
        val engine: UploaderEngine = engineOver(storage, handler)
        storage.close()

        val failure: Throwable? = runCatching { engine.enqueue(handler, "late") }.exceptionOrNull()

        assertTrue(failure != null, "an enqueue over a closed storage reported success")
        assertTrue(
            failure !is kotlinx.coroutines.CancellationException,
            "the caller was not cancelled, but its enqueue ended in $failure, which a coroutine treats as its own cancellation",
        )
    }

    @Test
    fun `a payload just under the row limit is accepted and read back`() = realTest {
        val storage: UploaderStorage = open()
        val handler = PlainHandler()
        val engine: UploaderEngine = engineOver(storage, handler)
        val payload: String = "x".repeat(900_000)

        assertNotNull(engine.enqueue(handler, payload))

        val rows = storage.store.getAllActive()
        assertEquals(1, rows.size)
        assertEquals(payload, rows.single().payload)
    }
}
