@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.Executor

/**
 * The one place in the process that calls `AudioManager.setCommunicationDevice` for the suite (Android 12, API 31, and
 * newer). The request is process-wide, so two features that each set and clear it undo each other.
 *
 * Obtained from [sharedCommunicationDeviceOwner]. Safe to call from any thread. Below API 31 there is no such request:
 * [request] refuses with [CommunicationDeviceRefusal.UNSUPPORTED] (Bluetooth SCO is the caller's job there).
 */
@ToolkitInternalApi
public interface CommunicationDeviceOwner {
    /**
     * Routes communication audio to [device] until the returned hold is released. The most recently requested live
     * device is in force.
     *
     * @throws CommunicationDeviceRefusedException when the platform cannot or will not take the device; nothing is
     * counted then.
     */
    public fun request(device: AudioDeviceInfo): CommunicationDeviceHold
}

/** One claim on the communication device. */
@ToolkitInternalApi
public interface CommunicationDeviceHold {
    /**
     * Gives the claim back; idempotent. The last release always clears the process's device request, also after somebody
     * else routed communication audio elsewhere, and does not request an earlier device again. An earlier release does
     * not overwrite a route somebody else chose.
     */
    public fun release()
}

/** Why a [CommunicationDeviceOwner.request] was refused. */
@ToolkitInternalApi
public enum class CommunicationDeviceRefusal {
    /** The Android version has no communication-device request (below API 31). */
    UNSUPPORTED,

    /** The platform answered `false`. */
    REFUSED,

    /** The platform threw (an invalid or vanished device, a missing permission). */
    FAILED,
}

/** The device request of [CommunicationDeviceOwner.request] did not take effect. */
@ToolkitInternalApi
public class CommunicationDeviceRefusedException(
    public val reason: CommunicationDeviceRefusal,
    cause: Throwable? = null,
) : RuntimeException("communication device request $reason", cause)

/** The process-wide [CommunicationDeviceOwner]; only the application context of [context] is kept. */
@ToolkitInternalApi
public fun sharedCommunicationDeviceOwner(context: Context): CommunicationDeviceOwner =
    SharedOwners.communicationDevice(context)

internal class DefaultCommunicationDeviceOwner(private val audioManager: AudioManager) : CommunicationDeviceOwner {

    private val lock: StateMachineLock = StateMachineLock()

    // All guarded by [lock].
    private val holds: MutableList<Hold> = mutableListOf()
    private var requested: AudioDeviceInfo? = null

    /** The requested device was seen in force, so a different one now means somebody else routed elsewhere. */
    private var confirmed: Boolean = false
    private var foreign: Boolean = false
    private var listener: Any? = null

    override fun request(device: AudioDeviceInfo): CommunicationDeviceHold {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.UNSUPPORTED)
        }
        return lock.exclusive {
            if (holds.isEmpty()) listen()
            try {
                apply(device)
            } catch (refused: CommunicationDeviceRefusedException) {
                if (holds.isEmpty()) unlisten()
                throw refused
            }
            val hold = Hold(device)
            holds.add(hold)
            hold
        }
    }

    private fun apply(device: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val accepted: Boolean = try {
            audioManager.setCommunicationDevice(device)
        } catch (error: IllegalArgumentException) {
            throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.FAILED, error)
        } catch (error: SecurityException) {
            throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.FAILED, error)
        }
        if (!accepted) throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.REFUSED)
        requested = device
        foreign = false
        confirmed = audioManager.communicationDevice?.isSameAs(device) == true
    }

    private fun release(hold: Hold): Unit = lock.exclusive {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@exclusive
        if (!holds.remove(hold)) return@exclusive
        val ours: AudioDeviceInfo = requested ?: return@exclusive
        val next: AudioDeviceInfo? = holds.lastOrNull()?.device
        if (next == null) {
            unlisten()
            requested = null
            // Clearing removes only this process's request, which would otherwise come back into force later. No earlier
            // device is requested again: the platform cannot tell an app's request from the system's default.
            audioManager.clearCommunicationDevice()
        } else if (!next.isSameAs(ours) && !foreign && !isForeign(audioManager.communicationDevice, ours)) {
            // Best effort: the previous device may be gone; the current route then stays until the last release.
            try {
                apply(next)
            } catch (_: CommunicationDeviceRefusedException) {
                // Nothing to do: see above.
            }
        }
    }

    private fun isForeign(current: AudioDeviceInfo?, ours: AudioDeviceInfo): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (!confirmed || current == null || current.isSameAs(ours)) return false
        // A disconnected device makes the system fall back by itself; that is not somebody else's choice.
        return audioManager.availableCommunicationDevices.any { it.isSameAs(ours) }
    }

    private fun onDeviceChanged(device: AudioDeviceInfo?): Unit = lock.submit {
        val ours: AudioDeviceInfo = requested ?: return@submit
        if (device != null && device.isSameAs(ours)) {
            confirmed = true
            foreign = false
        } else if (isForeign(device, ours)) {
            foreign = true
        }
    }

    private fun listen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val added = AudioManager.OnCommunicationDeviceChangedListener { onDeviceChanged(it) }
        // Direct executor: the callback only submits to the lock, which never blocks.
        audioManager.addOnCommunicationDeviceChangedListener(Executor { it.run() }, added)
        listener = added
    }

    private fun unlisten() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        (listener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
            audioManager.removeOnCommunicationDeviceChangedListener(it)
        }
        listener = null
    }

    private fun AudioDeviceInfo.isSameAs(other: AudioDeviceInfo): Boolean = id == other.id && type == other.type

    private inner class Hold(val device: AudioDeviceInfo) : CommunicationDeviceHold {
        override fun release() {
            release(this)
        }
    }
}
