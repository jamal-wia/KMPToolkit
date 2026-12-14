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
    private var modeOwner: DefaultAudioModeOwner? = null
    private var deviceOwner: CommunicationDeviceOwner? = null
    private var focusOwner: AudioFocusOwner? = null
    private var routeOwner: CommunicationRouteOwner? = null

    fun mode(context: Context): DefaultAudioModeOwner = lock.exclusive {
        // Built with the route owner, so that no mode hold is taken before the route watches them.
        modeOwner ?: DefaultAudioModeOwner(context.audioManager()).also { created ->
            modeOwner = created
            val platform = AndroidRoutePlatform(context.audioManager(), deviceLocked(context))
            routeOwner = DefaultCommunicationRouteOwner(platform, created)
        }
    }

    fun route(context: Context): CommunicationRouteOwner {
        mode(context)
        return lock.exclusive { checkNotNull(routeOwner) }
    }

    fun communicationDevice(context: Context): CommunicationDeviceOwner = lock.exclusive { deviceLocked(context) }

    private fun deviceLocked(context: Context): CommunicationDeviceOwner =
        deviceOwner ?: DefaultCommunicationDeviceOwner(context.audioManager()).also { deviceOwner = it }

    fun focus(context: Context): AudioFocusOwner = lock.exclusive {
        focusOwner ?: DefaultAudioFocusOwner(context.audioManager()).also { focusOwner = it }
    }

    private fun Context.audioManager(): AudioManager =
        applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
}
