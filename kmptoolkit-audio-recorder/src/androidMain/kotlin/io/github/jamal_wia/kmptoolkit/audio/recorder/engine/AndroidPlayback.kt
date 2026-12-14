@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusClaim
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusOwner
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceHold
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioFocusOwner
import io.github.jamal_wia.kmptoolkit.core.audio.sharedCommunicationDeviceOwner
import java.util.concurrent.Executor

/** What the playback policy of a recording needs from the platform. */
internal interface PlaybackPort {
    /** Stops or ducks the audio of other apps until closed; `null` when the system refuses. Never for MIX. */
    fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable?

    fun hasEarpiece(): Boolean

    /** A headset that carries the audio of a call, which the built-in choice must not take over. */
    fun hasCallHeadset(): Boolean

    /** Sends the audio of the communication mode to [output] until closed; `null` when the system refuses. */
    fun routeBuiltIn(output: BuiltInOutput): AutoCloseable?

    /** Where playback goes now; `null` where the platform does not tell. */
    fun output(inCommunicationMode: Boolean): AudioOutputKind?

    fun observeOutput(onChange: () -> Unit): AutoCloseable
}

/** A platform that is asked nothing and tells nothing. */
internal object NoPlaybackPort : PlaybackPort {
    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable = AutoCloseable {}

    override fun hasEarpiece(): Boolean = false

    override fun hasCallHeadset(): Boolean = false

    override fun routeBuiltIn(output: BuiltInOutput): AutoCloseable = AutoCloseable {}

    override fun output(inCommunicationMode: Boolean): AudioOutputKind? = null

    override fun observeOutput(onChange: () -> Unit): AutoCloseable = AutoCloseable {}
}

private val CALL_HEADSETS: Set<Int> = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

internal fun outputKindOf(type: Int): AudioOutputKind = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioOutputKind.SPEAKER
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
) : PlaybackPort {
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun holdFocus(otherApps: OtherAppsAudio): AutoCloseable? {
        val claim = AudioFocusClaim(
            gain = if (otherApps == OtherAppsAudio.DUCK) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            } else {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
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

    override fun hasCallHeadset(): Boolean = devices.outputs().any { it.type in CALL_HEADSETS }

    override fun routeBuiltIn(output: BuiltInOutput): AutoCloseable? {
        val speaker: Boolean = output == BuiltInOutput.LOUDSPEAKER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type: Int = if (speaker) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            val device: AudioDeviceInfo = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == type } ?: return null
            val hold: CommunicationDeviceHold = try {
                sharedCommunicationDeviceOwner(context).request(device)
            } catch (@Suppress("SwallowedException") refused: CommunicationDeviceRefusedException) {
                return null
            }
            return AutoCloseable { hold.release() }
        }
        @Suppress("DEPRECATION") // The speakerphone switch is the only way below API 31.
        val before: Boolean = audioManager.isSpeakerphoneOn
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = speaker
        return AutoCloseable {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = before
        }
    }

    override fun output(inCommunicationMode: Boolean): AudioOutputKind? {
        if (inCommunicationMode) {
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
