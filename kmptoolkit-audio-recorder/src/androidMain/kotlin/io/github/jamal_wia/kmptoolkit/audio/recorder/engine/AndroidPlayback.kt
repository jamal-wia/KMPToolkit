@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusClaim
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusOwner
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationRouteOwner
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationRouteWish
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.RouteBluetooth
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioFocusOwner
import io.github.jamal_wia.kmptoolkit.core.audio.sharedCommunicationRouteOwner
import java.util.concurrent.Executor

/** What the playback policy of a recording needs from the platform. */
internal interface PlaybackPort {
    /** Stops or ducks the audio of other apps until closed; `null` when the system refuses. Never for MIX. */
    fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable?

    fun hasEarpiece(): Boolean

    /**
     * Wishes [output] for the audio of the communication mode, whoever in the suite holds that mode, until released.
     */
    fun wishBuiltIn(output: BuiltInOutput, bluetooth: RouteBluetooth = RouteBluetooth.FOLLOW): RouteWish

    /** Where playback goes now; `null` where the platform does not tell. */
    fun output(inCommunicationMode: Boolean): AudioOutputKind?

    fun observeOutput(onChange: () -> Unit): AutoCloseable
}

/** A wish for a built-in output, as the port keeps it. */
internal interface RouteWish : AutoCloseable {
    /** Whether the system refused the route the last time one was requested. */
    val refused: Boolean

    /** What the recording does about Bluetooth now; see [RouteBluetooth]. */
    fun bluetooth(use: RouteBluetooth) {}
}

/** A platform that is asked nothing and tells nothing. */
internal object NoPlaybackPort : PlaybackPort {
    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable = AutoCloseable {}

    override fun hasEarpiece(): Boolean = false

    override fun wishBuiltIn(output: BuiltInOutput, bluetooth: RouteBluetooth): RouteWish = object : RouteWish {
        override val refused: Boolean = false

        override fun close() = Unit
    }

    override fun output(inCommunicationMode: Boolean): AudioOutputKind? = null

    override fun observeOutput(onChange: () -> Unit): AutoCloseable = AutoCloseable {}
}

internal fun outputKindOf(type: Int): AudioOutputKind = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioOutputKind.LOUDSPEAKER
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioOutputKind.EARPIECE
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioOutputKind.WIRED
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY ->
        AudioOutputKind.USB
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID,
    -> AudioOutputKind.BLUETOOTH
    else -> AudioOutputKind.OTHER
}

/** The port over `AudioManager` and the owners the suite shares. Only the application context is kept. */
internal class AndroidPlayback(
    private val context: Context,
    private val devices: DeviceCatalog,
    private val focus: AudioFocusOwner = sharedAudioFocusOwner(context),
    private val routes: CommunicationRouteOwner = sharedCommunicationRouteOwner(context),
) : PlaybackPort {
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable? {
        val claim = AudioFocusClaim(
            gain = when (otherApps) {
                OtherAppsAudio.STOP -> AudioManager.AUDIOFOCUS_GAIN
                OtherAppsAudio.DUCK -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                // MIX asks for nothing and never gets here.
                OtherAppsAudio.PAUSE, OtherAppsAudio.MIX -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            },
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            stream = AudioManager.STREAM_MUSIC,
        )
        // A change of the focus is none of the recording's business: calls and silencing are told on their own.
        val hold: AudioFocusHold = focus.acquire(claim) {} ?: return null
        return AutoCloseable { hold.release() }
    }

    override fun hasEarpiece(): Boolean =
        devices.outputs().any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }

    override fun wishBuiltIn(output: BuiltInOutput, bluetooth: RouteBluetooth): RouteWish {
        val wish: CommunicationRouteWish = routes.wish(
            if (output == BuiltInOutput.LOUDSPEAKER) BuiltInOutput.LOUDSPEAKER else BuiltInOutput.EARPIECE,
            bluetooth,
        )
        return object : RouteWish {
            override fun bluetooth(use: RouteBluetooth) = wish.bluetooth(use)

            override val refused: Boolean get() = wish.refused

            override fun close() = wish.release()
        }
    }

    override fun output(inCommunicationMode: Boolean): AudioOutputKind? {
        // A player of the suite may hold the call mode while the recording does not.
        if (inCommunicationMode || audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.communicationDevice?.let { outputKindOf(it.type) }
            } else {
                null
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val media: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        return audioManager.getAudioDevicesForAttributes(media).firstOrNull()?.let { outputKindOf(it.type) }
    }

    override fun observeOutput(onChange: () -> Unit): AutoCloseable {
        val watching: AutoCloseable = devices.observe(onChange)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return watching
        val routing = AudioManager.OnCommunicationDeviceChangedListener { onChange() }
        audioManager.addOnCommunicationDeviceChangedListener(Executor { it.run() }, routing)
        return AutoCloseable {
            audioManager.removeOnCommunicationDeviceChangedListener(routing)
            watching.close()
        }
    }
}
