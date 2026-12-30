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
     * Gives the claim back; idempotent. The last release always withdraws the process's own device request, also after
     * somebody else routed communication audio elsewhere. What is in force afterwards:
     * - the external device (a headset, a wired, USB, Bluetooth or BLE device, a hearing aid) that was in force before
     *   the first request, put back with a request of its own, when it is still available and nobody routed
     *   elsewhere in the meantime: the choice the app made before the suite asked is not lost;
     * - otherwise nothing is requested and the system routes by itself again. A built-in device (earpiece, speaker) is
     *   never put back: requesting it would stop the system from following a headset that connects later.
     *
     * An earlier release does not overwrite a route somebody else chose.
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

    /** The communication device in force before the first request of the current holds; null when none was. */
    private var before: AudioDeviceInfo? = null

    /** The requested device was seen in force, so a different one now means somebody else routed elsewhere. */
    private var confirmed: Boolean = false
    private var foreign: Boolean = false
    private var listener: Any? = null

    override fun request(device: AudioDeviceInfo): CommunicationDeviceHold {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.UNSUPPORTED)
        }
        return lock.exclusive {
            val first: Boolean = holds.isEmpty()
            if (first) listen()
            // Looked at before the request replaces it. The platform names the route in force, which may be the
            // system's own choice and not an app's request: only an external device is ever put back (see [release]).
            val earlier: AudioDeviceInfo? = if (first) audioManager.communicationDevice else null
            try {
                apply(device)
            } catch (refused: CommunicationDeviceRefusedException) {
                if (first) unlisten()
                throw refused
            }
            if (first) before = earlier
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
            val earlier: AudioDeviceInfo? = before
            before = null
            // The request of this process is always withdrawn. What the app had chosen before the first request is put
            // back only when it was an external device that is still there and nobody else routed elsewhere meanwhile;
            // a built-in device is not requested, so that the system keeps routing by itself.
            if (earlier != null && canPutBack(earlier, ours) && putBack(earlier)) return@exclusive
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

    private fun canPutBack(earlier: AudioDeviceInfo, ours: AudioDeviceInfo): Boolean =
        earlier.type in EXTERNAL_TYPES &&
            !foreign && !isForeign(audioManager.communicationDevice, ours) &&
            audioManager.availableCommunicationDevices.any { it.isSameAs(earlier) }

    /** Requests [device] in place of this process's own request; false when the platform refuses it. */
    private fun putBack(device: AudioDeviceInfo): Boolean = try {
        audioManager.setCommunicationDevice(device)
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        false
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

    private companion object {
        /** Devices an app chooses on purpose; the earpiece and the speaker are the system's own defaults. */
        val EXTERNAL_TYPES: Set<Int> = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }

    private inner class Hold(val device: AudioDeviceInfo) : CommunicationDeviceHold {
        override fun release() {
            release(this)
        }
    }
}
