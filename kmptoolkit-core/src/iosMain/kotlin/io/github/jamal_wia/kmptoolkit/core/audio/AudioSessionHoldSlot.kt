@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * The one session hold of an object that loads one source after another, such as a player engine.
 *
 * Each load names itself with an [Any] of its own (compared by identity). It takes over the hold of the
 * load before it with [adopt], replaces it with [acquire] (the new hold first, so the session is never
 * let go in between) and, if it fails, gives back what it owns with [release]; a load that a later one
 * has taken over from gives back nothing. [releaseAll] gives back whatever is held.
 *
 * Safe from any thread.
 */
@ToolkitInternalApi
public class AudioSessionHoldSlot(private val coordinator: AudioSessionCoordinator) {

    /** A plain class without `equals`, so every write to [held] is a real store. */
    private class Owned(val hold: AudioSessionHold, val owner: Any)

    private val held: MutableStateFlow<Owned?> = MutableStateFlow(null)

    /** Makes [owner] the owner of the current hold, if there is one. */
    public fun adopt(owner: Any) {
        held.update { current: Owned? -> current?.let { Owned(it.hold, owner) } }
    }

    /**
     * Acquires a hold for [owner], then releases the one held before. A refusal throws
     * [AudioSessionRefusedException] and leaves the slot as it was.
     */
    public fun acquire(need: AudioSessionNeed, owner: Any) {
        val fresh = Owned(coordinator.acquire(need), owner)
        held.getAndUpdate { fresh }?.hold?.release()
    }

    /** Releases the hold if [owner] owns it. */
    public fun release(owner: Any) {
        val current: Owned = held.value ?: return
        if (current.owner === owner && held.compareAndSet(current, null)) current.hold.release()
    }

    /** Releases the hold, whoever owns it. */
    public fun releaseAll() {
        held.getAndUpdate { null }?.hold?.release()
    }
}
