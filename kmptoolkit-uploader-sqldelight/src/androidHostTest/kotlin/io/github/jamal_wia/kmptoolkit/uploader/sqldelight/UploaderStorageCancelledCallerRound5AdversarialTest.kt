package io.github.jamal_wia.kmptoolkit.uploader.sqldelight

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.uploader.AttemptContext
import io.github.jamal_wia.kmptoolkit.uploader.ConflictPolicy
import io.github.jamal_wia.kmptoolkit.uploader.GiveUpPolicy
import io.github.jamal_wia.kmptoolkit.uploader.RetryPolicy
import io.github.jamal_wia.kmptoolkit.uploader.UploadField
import io.github.jamal_wia.kmptoolkit.uploader.UploadHandler
import io.github.jamal_wia.kmptoolkit.uploader.UploadPreparation
import io.github.jamal_wia.kmptoolkit.uploader.UploadRequest
import io.github.jamal_wia.kmptoolkit.uploader.UploadTransport
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngine
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngineRegistry
import io.github.jamal_wia.kmptoolkit.uploader.UploaderItem
import io.github.jamal_wia.kmptoolkit.uploader.createUploaderEngine
import io.github.jamal_wia.kmptoolkit.uploader.spi.UploaderStore
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith

/**
 * Round 5 (lifecycle): a REPLACE enqueue whose caller is cancelled once the write has landed, against the real SQLite
 * storage, whose calls hop to the database thread and report a cancelled caller when they return even though the
 * write committed.
 */
@RunWith(AndroidJUnit4::class)
class UploaderStorageCancelledCallerRound5AdversarialTest {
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

    private class Transport : UploadTransport {
        override val leaseMillis: Long = 600_000L
        val events: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        override fun launch(itemId: String, request: UploadRequest) {
            events.update { it + "launch:$itemId" }
        }

        override fun launch(itemId: String, isRehandOff: Boolean, request: UploadRequest) {
            events.update { it + "launch:$itemId" }
        }

        override fun cancel(itemId: String) {
            events.update { it + "cancel:$itemId" }
        }
    }

    private object QuickPolicy : RetryPolicy {
        override val maxDelayMillis: Long = 50L
        override val giveUp: GiveUpPolicy = GiveUpPolicy.Never
        override fun backoffMillis(attempts: Int): Long = 20L
    }

    private class SqlUploadHandler(transport: UploadTransport) : UploadHandler<String>(transport) {
        override val type: String = "adv.r5.upload"
        override val retryPolicy: RetryPolicy = QuickPolicy
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun prepareUpload(context: AttemptContext, payload: String): UploadPreparation =
            UploadPreparation.Proceed(UploadRequest("https://example.invalid/u", fields = listOf(UploadField.Text("a", payload))))
    }

    private fun open(): UploaderStorage {
        // timing-hygiene-ignore: TH3 name a unique database file name, not a scenario choice
        val name = "adv.a1r5.${Random.nextLong(0L, Long.MAX_VALUE)}"
        files += name
        return createUploaderStorage(application(), UploaderDatabaseConfig(name)).also { storages += it }
    }

    /** The insert commits, then the caller is cancelled and told so on return: what a dispatcher hop does. */
    private class CancelOnReturnStore(private val inner: UploaderStore) : UploaderStore by inner {
        var caller: Job? = null

        override suspend fun insertReplace(record: UploaderItem): UploaderItem? {
            val old: UploaderItem? = inner.insertReplace(record)
            caller?.cancel()
            currentCoroutineContext().ensureActive()
            return old
        }
    }

    private fun engineOver(storage: UploaderStorage, store: UploaderStore, handler: UploadHandler<*>, direct: Boolean): UploaderEngine {
        val job = Job().also { jobs += it }
        return createUploaderEngine(
            store = store,
            handlers = listOf(handler),
            scope = CoroutineScope(Dispatchers.Default + job),
            transactionRunner = if (direct) io.github.jamal_wia.kmptoolkit.uploader.spi.TransactionRunner.Direct else storage.transactionRunner,
        ).also { engines += it }
    }

    private fun realTest(seconds: Int = 90, body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = (seconds + 10).seconds) { withContext(Dispatchers.Default) { withTimeout(seconds.seconds) { body() } } }

    private suspend fun awaitLaunched(transport: Transport, count: Int) {
        withTimeout(30.seconds) { while (transport.events.value.count { it.startsWith("launch:") } < count) delay(5) }
    }

    /** Ids launched whose upload was never cancelled after its last launch. */
    private fun running(transport: Transport, ids: Collection<String>): List<String> {
        val events: List<String> = transport.events.value
        return ids.filter { id ->
            val last: Int = events.indexOfLast { it == "launch:$id" }
            last >= 0 && !events.drop(last + 1).contains("cancel:$id")
        }
    }

    private suspend fun CoroutineScope.replaceWithCancelledCaller(direct: Boolean): Pair<List<String>, List<String>> {
        val storage: UploaderStorage = open()
        val transport = Transport()
        val handler = SqlUploadHandler(transport)
        val store = CancelOnReturnStore(storage.store)
        val engine: UploaderEngine = engineOver(storage, store, handler, direct)
        engine.start()
        val old: String = engine.enqueue(handler, "old", uniqueKey = "k")!!
        awaitLaunched(transport, 1)
        val call: Job = launch(start = CoroutineStart.LAZY) {
            engine.enqueue(handler, "new", uniqueKey = "k", conflictPolicy = ConflictPolicy.REPLACE)
        }
        store.caller = call
        call.join()
        val gone: List<String> = listOf(old).filter { storage.store.getById(it) == null }
        val stillRunning: List<String> = running(transport, gone)
        engine.close()
        return gone to stillRunning
    }

    @Test
    fun `a REPLACE whose caller is cancelled while the call runs never leaves the superseded upload running over SQLite`() = realTest {
        val (_, stillRunning) = replaceWithCancelledCaller(direct = false)

        assertEquals(emptyList(), stillRunning, "the row was replaced; its upload still runs")
    }

    @Test
    fun `a REPLACE through the default direct runner whose caller is cancelled while the call runs never leaves the superseded upload running over SQLite`() = realTest {
        val (gone, stillRunning) = replaceWithCancelledCaller(direct = true)

        assertEquals(1, gone.size, "the superseded row was not deleted")
        assertEquals(emptyList(), stillRunning, "the row was replaced; its upload still runs")
    }
}
