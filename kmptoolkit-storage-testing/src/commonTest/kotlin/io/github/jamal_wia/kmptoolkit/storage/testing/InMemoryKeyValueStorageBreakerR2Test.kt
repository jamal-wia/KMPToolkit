package io.github.jamal_wia.kmptoolkit.storage.testing

import io.github.jamal_wia.kmptoolkit.storage.EncryptedKeyValueStorage
import io.github.jamal_wia.kmptoolkit.storage.StorageError
import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import io.github.jamal_wia.kmptoolkit.storage.errorOrNull
import io.github.jamal_wia.kmptoolkit.storage.getBooleanOr
import io.github.jamal_wia.kmptoolkit.storage.getInt
import io.github.jamal_wia.kmptoolkit.storage.getIntOr
import io.github.jamal_wia.kmptoolkit.storage.getLongOr
import io.github.jamal_wia.kmptoolkit.storage.getStringOr
import io.github.jamal_wia.kmptoolkit.storage.getStringOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 2 of group sto-api (STO-2/STO-3, plan 3.8, D-16, D-26, ticket release-5-1-0): the fixture's
 * text paths and its use through the deprecated `...Or` overloads that a [EncryptedKeyValueStorage]
 * receiver resolves to (the fixture is a `SecureKeyValueStorage`, D-16).
 *
 * Contract: the fixture mirrors the real stores (class KDoc), so a refused `put` carries no value and a
 * result read from it prints no value (D-26); an armed `failNextOperationWith` fails exactly one operation,
 * also when that operation is a deprecated helper; the fixture is safe from any number of threads.
 */
@OptIn(ExperimentalAtomicApi::class)
class InMemoryKeyValueStorageBreakerR2Test {

    private val secret: String = "s3cr3t-session-token-Kp42"

    @Test
    fun `a put refused for an unpaired surrogate carries neither the value nor any part of it`() = runTest {
        val storage = InMemoryKeyValueStorage()
        val value = "$secret\uD800"

        val result: StorageResult<Unit> = storage.put("token", value)

        val error: StorageError.InvalidValue = assertIs(result.errorOrNull(), "answered $result")
        val texts: MutableList<String> = mutableListOf(result.toString(), error.toString())
        var cause: Throwable? = error.cause
        while (cause != null) {
            texts += cause.toString()
            cause = cause.cause
        }
        for (text: String in texts) {
            assertFalse(text.contains(secret), "the refused put carries the value: $text")
        }
        assertTrue(storage.contents.isEmpty())
    }

    @Test
    fun `a result read from the fixture prints no stored value by D-26`() = runTest {
        val storage = InMemoryKeyValueStorage()
        assertTrue(storage.put("token", secret).isSuccessResult())
        assertTrue(storage.put("pin", "918273").isSuccessResult())

        val read: StorageResult<String?> = storage.get("token")
        val pin: StorageResult<Int?> = storage.getInt("pin")

        assertEquals(StorageResult.Success(secret), read, "control: the value is there")
        assertFalse(read.toString().contains(secret), "get() result prints the secret: $read")
        assertFalse(pin.toString().contains("918273"), "getInt() result prints the PIN: $pin")
    }

    @Test
    fun `an assertion that compares a fixture read does not put the secret in its message by D-26`() = runTest {
        val storage = InMemoryKeyValueStorage()
        assertTrue(storage.put("token", secret).isSuccessResult())

        val failure: AssertionError = assertFailsWith<AssertionError> {
            assertEquals(StorageResult.Success("some-other-value"), storage.get("token"))
        }

        assertFalse(failure.message.orEmpty().contains(secret), "assertion message: ${failure.message}")
    }

    @Suppress("DEPRECATION")
    @Test
    fun `a deprecated helper consumes exactly one armed failure`() = runTest {
        val storage = InMemoryKeyValueStorage()
        assertTrue(storage.put("n", "12").isSuccessResult())

        storage.failNextOperationWith = StorageError.Unavailable()
        assertEquals(-1, storage.getIntOr("n", -1), "the armed failure turns into the default")
        assertNull(storage.failNextOperationWith, "the helper did not consume the armed failure")
        assertEquals(12, storage.getIntOr("n", -1), "a second read was also failed: the helper read twice")

        storage.failNextOperationWith = StorageError.Unavailable()
        assertEquals("d", storage.getStringOr("n", "d"))
        assertEquals("12", storage.getStringOrNull("n"))
        storage.failNextOperationWith = StorageError.Unavailable()
        assertEquals(-1L, storage.getLongOr("n", -1L))
        assertEquals(12L, storage.getLongOr("n", -1L))
        storage.failNextOperationWith = StorageError.Unavailable()
        assertNull(storage.getStringOrNull("n"))
        assertEquals(true, storage.getBooleanOr("n", true), "12 is not a boolean, so the default")
        assertNull(storage.failNextOperationWith)
        assertEquals(listOf("n"), storage.writes, "no helper wrote anything")
    }

    private fun StorageResult<*>.isSuccessResult(): Boolean = this is StorageResult.Success

    private fun <T> StorageResult<T>.getOrNullResult(): T? = (this as? StorageResult.Success<T>)?.value
}
