package io.github.jamal_wia.kmptoolkit.uploader.testing

import io.github.jamal_wia.kmptoolkit.uploader.UploaderItem
import io.github.jamal_wia.kmptoolkit.uploader.UploaderItemState
import io.github.jamal_wia.kmptoolkit.uploader.spi.FailureDisposition
import io.github.jamal_wia.kmptoolkit.uploader.spi.KeepResult
import io.github.jamal_wia.kmptoolkit.uploader.spi.UploaderStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A complete [UploaderStore] backed by a list in memory — durable for exactly as long as the object
 * lives.
 *
 * It exists for two jobs:
 *
 * - **Running the real engine in a test.** Retry pacing, ordering channels, lease expiry and the
 *   settle races are all engine behavior, and testing them against a real store means a database,
 *   a driver and a temp directory. Against this one they are a `runTest` block.
 * - **Being a reference implementation.** It is the shortest complete answer to
 *   `docs/kmptoolkit-uploader/07-custom-store.md`, and passes
 *   [UploaderStoreContract] unmodified.
 *
 * It is *not* a fake in the loose sense: it implements the SPI contract exactly, including
 * insertion ordering, the parked-conflict rule, the compare-and-sets in [recordFailure],
 * [markInFlight] and [park] with the claim counter they advance, and no-op-on-absent-row everywhere. A test that passes against this store and
 * fails against your database has found a bug in your store, which is the point — for the SPI invariants, not for
 * cancellation timing: its calls never notice a cancelled caller, contended or not, whereas a store that hops to a database thread
 * does, even after its write committed. The engine is built for both kinds (see the Cancellation section of
 * [UploaderStore]).
 *
 * Thread-safe: every mutation runs under a [Mutex] that is taken non-cancellably, so a cancelled caller's write still lands and concurrent enqueues and settles behave the
 * way they would against a serialized database writer.
 *
 * @param initialItems items to start with, in insertion order — a convenient way to simulate "the
 *   previous process left this behind".
 */
public class InMemoryUploaderStore(
    initialItems: List<UploaderItem> = emptyList(),
) : UploaderStore {

    private val mutex = Mutex()

    /**
     * Runs a mutation under the lock, taking the lock non-cancellably: a contended `Mutex.lock` reports a cancelled
     * caller, which would make this store notice cancellation under load and not otherwise. Every write therefore lands,
     * contended or not, for a caller that is already cancelled.
     */
    private suspend fun <T> write(block: () -> T): T = withContext(NonCancellable) { mutex.withLock { block() } }

    private val state: MutableStateFlow<List<UploaderItem>> = MutableStateFlow(initialItems.toList())

    /**
     * Everything currently stored, in insertion order and in every state — the assertion surface a
     * test wants.
     *
     * Reading it is non-suspending, and it emits on every change.
     */
    public val items: StateFlow<List<UploaderItem>> = state

    /** A snapshot of [items] right now. */
    public fun snapshot(): List<UploaderItem> = state.value

    override suspend fun insertKeep(record: UploaderItem): KeepResult = write {
        val existing: UploaderItem? = findConflict(record)
        when (existing?.state) {
            // An in-flight delivery must win over a re-enqueue exactly like a waiting one.
            UploaderItemState.PENDING, UploaderItemState.IN_FLIGHT -> KeepResult.Kept
            // A parked item has no other revive path, so a fresh enqueue supersedes it — otherwise
            // its unique key would be permanently dead.
            UploaderItemState.PARKED -> {
                state.value = state.value.filterNot { it.id == existing.id } + record
                // Read and removed under the same lock, so what comes back is exactly what was superseded.
                KeepResult.Inserted(existing)
            }

            null -> {
                // sync-hygiene-ignore: SH2 guarded-by mutex
                state.value = state.value + record
                KeepResult.Inserted(null)
            }
        }
    }

    override suspend fun insertReplace(record: UploaderItem): UploaderItem? = write {
        val existing: UploaderItem? = findConflict(record)
        // Delete-and-append, never an in-place edit: the replacement enters at the tail of the
        // insertion sequence, so a repeatedly replaced key cannot hold its channel's head forever.
        state.value = state.value.filterNot { it.id == existing?.id } + record
        // Read and removed under the same lock, so what comes back is exactly what was superseded.
        existing
    }

    override suspend fun getAllActive(): List<UploaderItem> = state.value.filter {
        it.state == UploaderItemState.PENDING || it.state == UploaderItemState.IN_FLIGHT
    }

    override suspend fun getById(id: String): UploaderItem? = state.value.firstOrNull { it.id == id }

    override suspend fun recordFailure(
        id: String,
        attempts: Int,
        nextRunAtEpochMillis: Long,
        lastError: String?,
        expectedState: UploaderItemState,
        expectedClaim: Long,
        disposition: FailureDisposition,
    ): Boolean = write {
        // The optimistic guard: a claim that moved since the caller read it means the drain re-handed
        // this item or a settle got there first — either way the stale report must not clobber what is
        // there now.
        val current: UploaderItem = guarded(id, expectedState, expectedClaim) ?: return@write false
        // A give-up lands in this same write, so the row is never observable as PENDING once its
        // retry budget is spent.
        when (disposition) {
            FailureDisposition.DROP -> state.value = state.value.filterNot { it.id == id }
            FailureDisposition.RETRY, FailureDisposition.PARK -> replace(
                current.copy(
                    state = if (disposition == FailureDisposition.PARK) {
                        UploaderItemState.PARKED
                    } else {
                        UploaderItemState.PENDING
                    },
                    attempts = attempts,
                    nextRunAtEpochMillis = nextRunAtEpochMillis,
                    lastError = lastError,
                    leaseUntilEpochMillis = 0L,
                    claim = expectedClaim + 1,
                ),
            )
        }
        true
    }

    override suspend fun markInFlight(
        id: String,
        leaseUntilEpochMillis: Long,
        expectedState: UploaderItemState,
        expectedClaim: Long,
    ): Boolean = write {
        // Claimed only as the caller read it: a row parked or re-gated since then must stay that way.
        val current: UploaderItem = guarded(id, expectedState, expectedClaim) ?: return@write false
        replace(
            current.copy(
                state = UploaderItemState.IN_FLIGHT,
                leaseUntilEpochMillis = leaseUntilEpochMillis,
                claim = expectedClaim + 1,
            ),
        )
        true
    }

    override suspend fun park(
        id: String,
        lastError: String?,
        expectedState: UploaderItemState,
        expectedClaim: Long,
    ): Boolean = write {
        // Parked only as the caller read it: a re-hand since then has made this a verdict on an attempt
        // the engine no longer runs.
        val current: UploaderItem = guarded(id, expectedState, expectedClaim) ?: return@write false
        replace(
            current.copy(
                state = UploaderItemState.PARKED,
                lastError = lastError,
                leaseUntilEpochMillis = 0L,
                claim = expectedClaim + 1,
            ),
        )
        true
    }

    /** The row [id] if it is still in [expectedState] under [expectedClaim]; call under [mutex]. */
    private fun guarded(id: String, expectedState: UploaderItemState, expectedClaim: Long): UploaderItem? =
        state.value.firstOrNull { it.id == id }?.takeIf { it.state == expectedState && it.claim == expectedClaim }

    override suspend fun deleteById(id: String): Unit = write {
        state.value = state.value.filterNot { it.id == id }
    }

    override suspend fun deleteByTag(tag: String): List<UploaderItem> = write {
        val (removed: List<UploaderItem>, kept: List<UploaderItem>) = state.value.partition { it.tag == tag }
        state.value = kept
        removed
    }

    override fun observeByType(type: String): Flow<List<UploaderItem>> =
        state.map { items -> items.filter { it.type == type } }

    override suspend fun clearAll(): Unit = write {
        state.value = emptyList()
    }

    /** The queued item sharing [record]'s dedup identity, or `null`. A null key never conflicts. */
    private fun findConflict(record: UploaderItem): UploaderItem? {
        val key: String = record.uniqueKey ?: return null
        return state.value.firstOrNull { it.type == record.type && it.uniqueKey == key }
    }

    /** Replaces an item **in place**, preserving its position in the insertion sequence. */
    private fun replace(updated: UploaderItem) {
        state.value = state.value.map { if (it.id == updated.id) updated else it }
    }
}
