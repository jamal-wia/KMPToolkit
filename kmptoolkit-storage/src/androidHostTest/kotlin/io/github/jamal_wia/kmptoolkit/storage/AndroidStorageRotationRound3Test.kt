package io.github.jamal_wia.kmptoolkit.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import java.util.UUID
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Android stores over several instances of one preferences file: a key that the platform replaced,
 * and a device id requested by callers that are cancelled while they wait.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidStorageRotationRound3Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun uniqueName(prefix: String): String = "$prefix${UUID.randomUUID().toString().replace("-", "")}"

    // -- A key replaced while values are written -------------------------------------------------------------

    private class MortalKey(private val real: SecretKey) : SecretKey {
        var dead: Boolean by stateCell(false)

        override fun getAlgorithm(): String = real.algorithm
        override fun getFormat(): String = real.format
        override fun getEncoded(): ByteArray = if (dead) ByteArray(5) else real.encoded
    }

    private class SwitchableKeyStore(current: SecretKey) : AliasedKeyStore {
        var current: SecretKey by stateCell(current)

        override fun existingKey(alias: String, mayDelete: Boolean): SecretKey = current
        override fun deleteKey(alias: String): Unit = error("only a permanent rejection deletes a key")

        override fun generateKey(alias: String): SecretKey = error("an existing key is always answered")
    }

    @Test
    fun `two secure instances over a key the platform replaced never return a foreign plaintext and recover`() {
        val alias: String = uniqueName("storm.alias.")
        val preferences = context.getSharedPreferences(uniqueName("rotate"), Context.MODE_PRIVATE)
        var mortal = MortalKey(TestKeys.generate())
        val keyStore = SwitchableKeyStore(mortal)

        fun instance(): KeyValueStorage = AndroidSecureKeyValueStorage(
            preferences = preferences,
            cipher = KeystoreValueCipher(AndroidKeystoreKeySource(alias, keyStore)),
            dispatcher = Dispatchers.IO,
        )

        val instances: List<KeyValueStorage> = listOf(instance(), instance())
        runBlocking {
            assertEquals(StorageResult.Success(Unit), instances[0].put("k", "before"))
            assertEquals("before", instances[1].get("k").getOrNull())
        }
        // The platform replaces the key: the old handle stops working, the new one is filed.
        val previous: MortalKey = mortal
        mortal = MortalKey(TestKeys.generate())
        keyStore.current = mortal
        previous.dead = true
        runBlocking {
            for (storage: KeyValueStorage in instances) {
                val read: StorageResult<String?> = storage.get("k")
                assertTrue(
                    read is StorageResult.Failure && (read.error is StorageError.Undecryptable || read.error is StorageError.Unavailable),
                    "an entry of the replaced key read as $read",
                )
            }
        }

        // The platform settles on one key: every instance must work again, within a bound.
        runBlocking {
            withTimeout(10_000) {
                for ((index: Int, storage: KeyValueStorage) in instances.withIndex()) {
                    val put: StorageResult<Unit> = storage.put("after$index", "settled$index")
                    assertEquals(StorageResult.Success(Unit), put, "instance $index could not write once the key settled")
                    assertEquals("settled$index", storage.get("after$index").getOrNull(), "instance $index")
                    val other: KeyValueStorage = instances[1 - index]
                    assertEquals("settled$index", other.get("after$index").getOrNull(), "instance ${1 - index} reading instance $index")
                }
            }
        }
    }

    // -- A device id requested by callers that are cancelled while they wait -----------------------------------

    private class SlowReads(private val inner: KeyValueStorage) : KeyValueStorage by inner {
        override suspend fun get(key: String): StorageResult<String?> {
            withContext(Dispatchers.IO) { Thread.sleep(2) }
            return inner.get(key)
        }
    }

    @Test
    fun `a device id requested by several callers half of them cancelled while they wait is one id and the lock is free afterwards`() {
        val config = StorageConfig(uniqueName("idcancel"))
        run {
            val key = "id"
            val storages: List<KeyValueStorage> = List(3) { SlowReads(createKeyValueStorage(context, config)) }
            val providers: List<DeviceIdProvider> = storages.map { DeviceIdProvider(it, key) }
            val ids: List<String> = runBlocking(Dispatchers.Default) {
                withTimeout(30_000) {
                    val callers = List(4) { index: Int ->
                        async {
                            providers[index % 3].current()
                        }
                    }
                    // Cancel every second caller after a random short delay.
                    callers.forEachIndexed { index: Int, caller ->
                        if (index % 2 == 1) launch {
                            delay((index % 7).toLong())
                            caller.cancel()
                        }
                    }
                    callers.mapIndexedNotNull { index: Int, caller ->
                        if (index % 2 == 1) {
                            runCatching { caller.await() }.getOrNull()
                        } else {
                            caller.await()
                        }
                    }
                }
            }
            assertEquals(1, ids.toSet().size, "callers disagree: ${ids.toSet()}")
            val persisted: String? = runBlocking { storages[0].get(key).getOrNull() }
            assertEquals(ids.first(), persisted)
            assertEquals(persisted, runBlocking { withTimeout(5_000) { providers[1].current() } }, "the lock stayed taken or the id changed")
        }
    }
}
