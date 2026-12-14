@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioManager
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/** The per-process owners: the mode and the communication device are process-wide, so there is one owner of each. */
internal object SharedOwners {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by [lock].
    private var modeOwner: AudioModeOwner? = null
    private var deviceOwner: CommunicationDeviceOwner? = null
    private var focusOwner: AudioFocusOwner? = null

    fun mode(context: Context): AudioModeOwner = lock.exclusive {
        modeOwner ?: DefaultAudioModeOwner(context.audioManager()).also { modeOwner = it }
    }

    fun communicationDevice(context: Context): CommunicationDeviceOwner = lock.exclusive {
        deviceOwner ?: DefaultCommunicationDeviceOwner(context.audioManager()).also { deviceOwner = it }
    }

    fun focus(context: Context): AudioFocusOwner = lock.exclusive {
        focusOwner ?: DefaultAudioFocusOwner(context.audioManager()).also { focusOwner = it }
    }

    private fun Context.audioManager(): AudioManager =
        applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
}
