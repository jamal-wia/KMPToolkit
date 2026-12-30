package io.github.jamal_wia.kmptoolkit.storage

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.CoreFoundation.CFDictionaryRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Breaker round 2 of group sto-ios (ticket 5.1.0, STO-5): attacks on the round-2 resolution of the default access group
 * (unique probe account, no lookup; fix of breaker M2) that `clear()` of an `accessGroup = null` store runs first.
 *
 * Contract (D-18; KDoc of [DefaultAccessGroup] and `IosSecureKeyValueStorage.clear`; docs/kmptoolkit-storage/
 * 05-platform-notes.md): `clear()` deletes the store's items in exactly the app's default group, fails closed when the
 * group cannot be resolved, and "nothing is left behind silently": the probe is removed before `resolve()` returns,
 * on every path, and a probe of another group is never touched.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosDefaultAccessGroupBreakerR2Test {

    private val probeService: String = KeychainQueries.probeService(STORE_SERVICE)

    /**
     * The model, except that a successful `SecItemAdd` answers without a group in its attributes: the one success path of
     * [DefaultAccessGroup.resolve] that does not reach the probe's delete. The item IS added (the add succeeded).
     */
    private class AddAnswersNoGroup(val inner: InMemoryKeychainPort) : KeychainPort by inner {
        override fun addReadingAccessGroup(query: CFDictionaryRef): KeychainAccessGroup =
            KeychainAccessGroup(inner.addReadingAccessGroup(query).status, group = null)
    }

    @Test
    fun `an add that succeeds without reporting its group fails closed and leaves no probe behind`() = runTest {
        // DefaultAccessGroup.resolve(): `val group = added.group ?: return unreadableGroup()` returns before the
        // probe's delete. The probe was added (status success), so every such clear() files one more item under the
        // probe service, forever: the Keychain grows by one item per call and nothing ever sweeps it (the sweep needs
        // the group this path does not know). The probe has an account of its own, so it can be deleted by that account
        // without naming a group, touching nothing else.
        val inner = InMemoryKeychainPort()
        inner.seed(inner.item("a", group = "TEAM.default"))
        inner.seed(inner.item("b", group = "TEAM.shared"))
        val store: IosSecureKeyValueStorage = storeOver(AddAnswersNoGroup(inner))

        val results: List<StorageResult<Unit>> = (1..CLEARS).map { store.clear() }

        assertEquals(
            CLEARS,
            inner.calls.count { it.operation == "addReadingAccessGroup" && it.query["service"] == probeService },
            "control: every clear added a probe",
        )
        assertTrue(results.all { it is StorageResult.Failure }, "fail closed: a clear with no known group fails: $results")
        assertEquals(2, inner.items.count { it.service == STORE_SERVICE }, "fail closed: no store item deleted")
        val probes: List<InMemoryKeychainPort.Item> = inner.items.filter { it.service == probeService }
        assertTrue(
            probes.isEmpty(),
            "$CLEARS failed clears left ${probes.size} probe items behind (one per call, never swept): " +
                "${probes.map { it.group to it.account }}; calls: ${inner.operations()}",
        )
    }

    private companion object {
        const val CLEARS: Int = 5
    }
}
