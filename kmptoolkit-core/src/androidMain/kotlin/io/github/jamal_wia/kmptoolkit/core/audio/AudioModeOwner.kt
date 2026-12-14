@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioManager
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * The one place in the process that changes `AudioManager.mode` for the suite: the mode is process-wide, so two
 * features that each set and restore it on their own undo each other.
 *
 * Obtained from [sharedAudioModeOwner]. Safe to call from any thread.
 */
@ToolkitInternalApi
public interface AudioModeOwner {
    /**
     * Sets [mode] (an `AudioManager.MODE_*` constant) and keeps it until the returned hold is released. The first live
     * hold remembers the mode it found; the most recently acquired live hold decides the mode in force.
     *
     * The platform may ignore the request (an app without `MODIFY_AUDIO_SETTINGS`); the library declares no permission.
     */
    public fun acquire(mode: Int): AudioModeHold
}

/** One claim on the audio mode. */
@ToolkitInternalApi
public interface AudioModeHold {
    /**
     * Gives the claim back; idempotent. The last release restores the mode the first hold found, unless another
     * component changed the mode meanwhile, in which case it is left as it is.
     */
    public fun release()
}

/** The process-wide [AudioModeOwner]; only the application context of [context] is kept. */
@ToolkitInternalApi
public fun sharedAudioModeOwner(context: Context): AudioModeOwner = SharedOwners.mode(context)

internal class DefaultAudioModeOwner(private val audioManager: AudioManager) : AudioModeOwner {

    private val lock: StateMachineLock = StateMachineLock()

    // All guarded by [lock]: the platform call and the bookkeeping of one transition must not interleave with another.
    private val holds: MutableList<Hold> = mutableListOf()
    private var baseline: Int = AudioManager.MODE_NORMAL
    private var applied: Int = AudioManager.MODE_NORMAL

    override fun acquire(mode: Int): AudioModeHold = lock.exclusive {
        val first: Boolean = holds.isEmpty()
        val found: Int = if (first) audioManager.mode else baseline
        // Set before counting: a call that throws leaves no hold behind.
        if (first || mode != applied) audioManager.mode = mode
        baseline = found
        applied = mode
        val hold = Hold(mode)
        holds.add(hold)
        hold
    }

    private fun release(hold: Hold): Unit = lock.exclusive {
        if (!holds.remove(hold)) return@exclusive
        val target: Int = holds.lastOrNull()?.mode ?: baseline
        // The last release writes even when the mode already equals the baseline: the platform applies a mode request
        // asynchronously, so the value read back right after an acquire can still be the old one.
        if (holds.isNotEmpty() && target == applied) return@exclusive
        val current: Int = audioManager.mode
        if (current == applied || current == baseline) {
            audioManager.mode = target
            applied = target
        }
    }

    private inner class Hold(val mode: Int) : AudioModeHold {
        override fun release() {
            release(this)
        }
    }
}
