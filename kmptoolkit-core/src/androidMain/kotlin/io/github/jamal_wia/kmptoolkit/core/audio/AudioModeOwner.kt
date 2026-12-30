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
     * Gives the claim back; idempotent. The last release always withdraws the process's mode request by writing the
     * mode the first hold found, also after somebody else changed the mode. Only `MODE_NORMAL` and
     * `MODE_IN_COMMUNICATION` are written back; any other found mode becomes `MODE_NORMAL`. An earlier release does not
     * overwrite a mode somebody else set.
     */
    public fun release()

    /**
     * Writes the mode in force again while this claim is live. Android 12 and newer set aside the mode of an app that
     * had no playback or capture for a while; an app that starts again says so once more.
     */
    public fun reassert()
}

/** The process-wide [AudioModeOwner]; only the application context of [context] is kept. */
@ToolkitInternalApi
public fun sharedAudioModeOwner(context: Context): AudioModeOwner = SharedOwners.mode(context)

/** `AudioManager.mode`, behind a seam so a test can delay when a write takes effect, as the platform does. */
internal interface ModeControl {
    var mode: Int
}

internal class DefaultAudioModeOwner(private val control: ModeControl) : AudioModeOwner {

    constructor(audioManager: AudioManager) : this(
        object : ModeControl {
            override var mode: Int
                get() = audioManager.mode
                set(value) {
                    audioManager.mode = value
                }
        },
    )

    private val lock: StateMachineLock = StateMachineLock()

    private var observer: (() -> Unit)? = null // under the lock

    /** Whether any live hold keeps the communication mode. */
    val communicating: Boolean
        get() = lock.exclusive { holds.any { it.mode == AudioManager.MODE_IN_COMMUNICATION } }

    /** Calls [onChange], outside the lock, after every hold taken or given back. */
    fun observe(onChange: () -> Unit) {
        lock.exclusive { observer = onChange }
    }

    private fun changed() {
        lock.exclusive { observer }?.invoke()
    }

    // All guarded by [lock]: the platform call and the bookkeeping of one transition must not interleave with another.
    private val holds: MutableList<Hold> = mutableListOf()
    private var baseline: Int = AudioManager.MODE_NORMAL
    private var applied: Int = AudioManager.MODE_NORMAL

    /** What the last release of the previous epoch replaced and wrote; `null` before the first one. */
    private var previous: Restore? = null

    override fun acquire(mode: Int): AudioModeHold = take(mode).also { changed() }

    private fun take(mode: Int): AudioModeHold = lock.exclusive {
        val first: Boolean = holds.isEmpty()
        val found: Int = if (first) baselineFor(control.mode) else baseline
        // Set before counting: a call that throws leaves no hold behind.
        if (first || mode != applied) control.mode = mode
        baseline = found
        applied = mode
        val hold = Hold(mode)
        holds.add(hold)
        hold
    }

    /**
     * The mode to write back for an epoch that found [read]. The platform applies a write late, so a read can still be
     * what the previous epoch had applied; then what that epoch restored is what will be in force.
     */
    private fun baselineFor(read: Int): Int {
        val last: Restore? = previous
        val found: Int = if (last != null && read == last.replaced) last.written else read
        return if (found == AudioManager.MODE_IN_COMMUNICATION) found else AudioManager.MODE_NORMAL
    }

    private fun release(hold: Hold): Unit = lock.exclusive {
        if (!holds.remove(hold)) return@exclusive
        val next: Hold? = holds.lastOrNull()
        if (next == null) {
            // Written whatever is in force: it withdraws this process's request, which would otherwise come back.
            control.mode = baseline
            previous = Restore(replaced = applied, written = baseline)
            return@exclusive
        }
        if (next.mode == applied) return@exclusive
        val current: Int = control.mode
        if (current == applied || current == baseline) {
            control.mode = next.mode
            applied = next.mode
        }
    }

    private fun reassert(hold: Hold): Unit = lock.exclusive {
        if (hold in holds) control.mode = applied
    }

    private class Restore(val replaced: Int, val written: Int)

    private inner class Hold(val mode: Int) : AudioModeHold {
        override fun release() {
            release(this)
            changed()
        }

        override fun reassert() {
            reassert(this)
        }
    }
}
