package io.github.jamal_wia.kmptoolkit.uploader

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Leases of hand-off claims whose outcome is not known yet, by item id (rule P3 of the [DefaultUploaderEngine] class
 * KDoc). Entries live for one claim write.
 *
 * Every engine that read the same row computes the same claim number, so after an overlap (a closed engine whose claim
 * write is still pending, and its replacement) the claim cannot tell the two writes apart. The lease can: it is stored
 * exactly, so a hand-off that reserved a lease no other unresolved claim of its item holds recognises its own claim by
 * reading the row back. The set is per process on purpose: two engines over one database in two processes are outside
 * the contract.
 */
internal object ClaimsInDoubt {

    private val held: MutableStateFlow<Map<String, Set<Long>>> = MutableStateFlow(emptyMap())

    /**
     * Returns [lease], or the nearest later value that no unresolved claim of [id] holds, and holds it until [drop].
     * Without an overlap nothing is shifted; in one, the later claim's lease is a millisecond longer. At the very top of
     * the `Long` range, where nothing is longer, the lease is a millisecond shorter instead, so the grants stay
     * distinct there too.
     */
    fun reserve(id: String, lease: Long): Long {
        var granted: Long = lease
        held.update { map ->
            val taken: Set<Long> = map[id].orEmpty()
            var candidate: Long = lease
            while (candidate in taken && candidate < Long.MAX_VALUE) candidate++
            if (candidate in taken) {
                // [lease] and everything above it is held: the top of the range. Look below instead.
                candidate = lease
                while (candidate in taken) candidate--
            }
            granted = candidate
            map + (id to (taken + candidate))
        }
        return granted
    }

    /** Releases the reservation [reserve] granted. */
    fun drop(id: String, lease: Long) {
        held.update { map ->
            val remaining: Set<Long> = map[id].orEmpty() - lease
            if (remaining.isEmpty()) map - id else map + (id to remaining)
        }
    }

    // Release wake: the release of a claim belongs to rule P3, and so does telling the engine that replaced the releaser.

    // One holder per registration, without equals (D-9): a handle removes exactly its own entry, even when the same
    // callback instance (or an equal one) was registered twice. The callback sits in a cell the handle empties on
    // dispose, so a handle the caller keeps after the registration ended does not keep the engine's closure reachable.
    // The callback is wrapped once more in a holder without equals, so emptying the cell never runs a consumer's equals.
    private class Callback(val run: () -> Unit)

    private class Wake(call: () -> Unit) {
        val call: MutableStateFlow<Callback?> = MutableStateFlow(Callback(call))
    }

    private val wakes: MutableStateFlow<List<Wake>> = MutableStateFlow(emptyList())

    /** How many engines are registered for a release wake. For tests that pin the registrations do not leak. */
    internal val wakeCount: Int
        get() = wakes.value.size

    /**
     * Registers [wake] to be called whenever a claim is released ([announceRelease]), until the handle is disposed.
     * Disposing drops every reference to [wake], from the registry and from the handle, so a handle kept after
     * that pins nothing the callback captured.
     * The callback runs on whatever thread finishes the release, so it must be thread-safe, non-blocking and never
     * throw: an engine passes its `trigger()`, a send to a conflated channel.
     */
    fun onRelease(wake: () -> Unit): DisposableHandle {
        val entry: Wake = Wake(wake)
        wakes.update { it + entry }
        return DisposableHandle {
            wakes.update { list -> list.filterNot { it === entry } }
            entry.call.value = null
        }
    }

    /**
     * Tells every registered engine that a claim was just released: its item is pending again, and the engine that
     * replaced the releaser, which saw the claim live and armed its alarm for the lease, should start it at once.
     * A wake only causes a pass; nothing is written because of it.
     */
    fun announceRelease() {
        val snapshot: List<Wake> = wakes.value
        snapshot.forEach { it.call.value?.run?.invoke() }
    }
}
