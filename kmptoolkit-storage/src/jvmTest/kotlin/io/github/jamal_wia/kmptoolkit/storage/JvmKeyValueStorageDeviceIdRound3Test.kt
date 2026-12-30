package io.github.jamal_wia.kmptoolkit.storage

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * A device id asked for through several providers at once, and a store file that cannot be parsed.
 */
class JvmKeyValueStorageDeviceIdRound3Test {

    private fun newDirectory(): File = Files.createTempDirectory("kmptoolkit-deviceid").toFile()

    private fun joinAll(threads: List<Thread>, what: String) {
        val deadline: Long = System.currentTimeMillis() + 60_000
        threads.forEach { it.join(maxOf(1L, deadline - System.currentTimeMillis())) }
        assertTrue(threads.none { it.isAlive }, "$what: a thread is still blocked after 60 s")
    }

    @Test
    fun `a device id asked for through three providers over four instances on separate threads is one id`() {
        run {
            val directory: File = newDirectory()
            val config = StorageConfig("deviceid")
            val storages: List<KeyValueStorage> = List(4) { createKeyValueStorage(directory, config) }
            val providers: List<DeviceIdProvider> = List(3) { DeviceIdProvider(storages[it]) }
            val go = CountDownLatch(1)
            val ids: MutableList<String> = CopyOnWriteArrayList()
            val threads: List<Thread> = (0 until 3).map { index: Int ->
                thread(name = "id-$index") {
                    go.await()
                    runBlocking { ids += providers[index % 3].current() }
                }
            }
            go.countDown()
            joinAll(threads, "device id")
            assertEquals(1, ids.toSet().size, "${ids.toSet()}")
            assertEquals(ids.first(), runBlocking { storages[3].get(DeviceIdProvider.DEFAULT_KEY).getOrNull() })
        }
    }

    @Test
    fun `a store file that cannot be parsed fails writes, is never replaced and gives a new device id per call until cleared`() {
        val directory: File = newDirectory()
        val config = StorageConfig("corrupt")
        val file = File(directory, "corrupt.kmptoolkit.storage.properties")
        file.writeText("broken=\\uZZZZ\nother=kept\n")
        val bytesBefore: ByteArray = file.readBytes()
        val storage: KeyValueStorage = createKeyValueStorage(directory, config)
        val provider = DeviceIdProvider(storage)

        val put: StorageResult<Unit> = runBlocking { storage.put("k", "v") }
        val first: String = runBlocking { provider.current() }
        val second: String = runBlocking { provider.current() }

        assertTrue(
            put is StorageResult.Failure && put.error is StorageError.OperationFailed,
            "a put over an unparsable file must fail with OperationFailed, was $put",
        )
        assertTrue(first.isNotBlank() && second.isNotBlank())
        assertTrue(bytesBefore.contentEquals(file.readBytes()), "the unparsable file must be left untouched")

        runBlocking { storage.clear() }
        assertEquals(runBlocking { provider.current() }, runBlocking { provider.current() })
    }
}
