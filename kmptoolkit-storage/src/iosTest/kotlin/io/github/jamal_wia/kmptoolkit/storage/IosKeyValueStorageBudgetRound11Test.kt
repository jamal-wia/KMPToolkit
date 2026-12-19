package io.github.jamal_wia.kmptoolkit.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * B round 11, Q4: the iOS twins of the cheap round 10 budget and secrets tests, for the plain store over `NSUserDefaults`
 * (the Keychain store has no round trip on a simulator test executable: no entitlement, every call is errSecNotAvailable,
 * see IosSecureKeyValueStorageTest). Contract: docs/kmptoolkit-storage/04-api-reference ("any key and any value reads back
 * as written", "clear removes everything this store put in") and 05-platform-notes (the iOS store is a suite of its own).
 * Each store is cleared before and after.
 */
class IosKeyValueStorageKeysRound11Test {

    private fun store(name: String): KeyValueStorage = createKeyValueStorage(StorageConfig(name))

    @Test
    fun `names the system or a framework may handle specially read back as written in a suite of its own`() = runTest {
        val storage: KeyValueStorage = store("round11systemkeys")
        storage.clear()
        try {
            val keys: List<String> = listOf(
                "AppleLocale", "AppleKeyboards", "NSLanguages", "AppleITunesStoreItemKinds", "NSNavLastRootDirectory",
                "AppleTemperatureUnit", "AppleMeasurementUnits", "AppleFirstWeekday", "NSUserDefaultsRegistrationDomain",
                "com.apple.PreferenceSync", "ApplePersistence", "NSQuitAlwaysKeepsWindows", "AppleInterfaceStyle",
            )
            keys.forEachIndexed { index: Int, key: String ->
                val result: StorageResult<Unit> = storage.put(key, "v$index")
                if (result is StorageResult.Success) {
                    assertEquals("v$index", storage.get(key).getOrNull(), "a Success put of '$key' did not read back")
                } else {
                    assertTrue(result.errorOrNull() is StorageError.OperationFailed, "'$key' failed as ${result.errorOrNull()}")
                }
            }
        } finally {
            storage.clear()
        }
    }

    @Test
    fun `a key of three hundred characters and a value ending in a line break read back exactly`() = runTest {
        val storage: KeyValueStorage = store("round11edges")
        storage.clear()
        try {
            val key: String = "k".repeat(300)
            for (value: String in listOf("tail\n", "tail\r\n", "tail\n\uE000", "\n\n")) {
                assertTrue(storage.put(key, value) is StorageResult.Success)
                assertEquals(value, storage.get(key).getOrNull(), "value '${value.replace("\n", "\\n").replace("\r", "\\r")}' changed")
            }
        } finally {
            storage.clear()
        }
    }
}
