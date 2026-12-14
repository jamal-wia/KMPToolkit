@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortLineOut
import platform.AVFAudio.AVAudioSessionPortUSBAudio

/**
 * The session options of a capture: the selection decides which ports the system offers at all, [playback]
 * where the sound goes meanwhile. `PlayAndRecord` without them plays through the earpiece, drops Bluetooth
 * headsets and stops other apps.
 */
internal fun iosRouteOptions(selection: InputSelection, asked: PlaybackPolicy?): AudioSessionOptions {
    // No wish of the app: loudspeaker and stopping other apps, which is what a two-way conversation needs.
    val playback: PlaybackPolicy = asked ?: PlaybackPolicy()
    val headset: InputSelection.BluetoothHeadset? = selection as? InputSelection.BluetoothHeadset
    return AudioSessionOptions(
        bluetoothHfp = headset != null,
        // Output only, so it never takes the microphone of a headset that was not asked for.
        bluetoothA2dp = true,
        bluetoothHighQualityRecording = headset?.preferHighQuality == true,
        defaultToSpeaker = playback.builtInOutput == BuiltInOutput.Loudspeaker,
        mixWithOthers = playback.otherApps == OtherAppsAudio.Mix,
        duckOthers = playback.otherApps == OtherAppsAudio.Duck,
    )
}

/** The output kind of an `AVAudioSessionPort` output type. */
internal fun iosOutputKind(portType: String?): AudioOutputKind = when (portType) {
    AVAudioSessionPortBuiltInSpeaker -> AudioOutputKind.SPEAKER
    AVAudioSessionPortBuiltInReceiver -> AudioOutputKind.EARPIECE
    AVAudioSessionPortHeadphones, AVAudioSessionPortLineOut -> AudioOutputKind.WIRED
    AVAudioSessionPortUSBAudio -> AudioOutputKind.USB
    AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothLE ->
        AudioOutputKind.BLUETOOTH
    null -> AudioOutputKind.UNKNOWN
    else -> AudioOutputKind.OTHER
}

private const val CANNOT_START_RECORDING: Long = 561145187L // '!rec'
private const val INSUFFICIENT_PRIORITY: Long = 561017449L // '!pri'
private const val SIRI_IS_RECORDING: Long = 1936290409L // 'siri'

/** Why the system refused to start, where its error code says so. */
internal fun iosStartRefusal(errorCode: Long?): StartRefusal? = when (errorCode) {
    CANNOT_START_RECORDING -> StartRefusal.BACKGROUND_RESTRICTED
    INSUFFICIENT_PRIORITY, SIRI_IS_RECORDING -> StartRefusal.BUSY
    else -> null
}

internal sealed interface IosRoute {
    /** [port] to prefer, `null` to leave the choice to the system. */
    class Port(val port: AudioDeviceInfo?) : IosRoute

    class Unavailable(val error: RecorderError) : IosRoute
}

/** Picks the port among [inputs], which the system lists only after the session has the selection's options. */
internal fun iosRoute(selection: InputSelection, inputs: List<AudioDeviceInfo>): IosRoute {
    fun required(vararg kinds: InputKind): IosRoute = inputs.firstOrNull { it.kind in kinds }
        ?.let { IosRoute.Port(it) }
        ?: IosRoute.Unavailable(RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT)))

    return when (selection) {
        InputSelection.SystemDefault -> IosRoute.Port(null)
        InputSelection.BuiltIn, InputSelection.BuiltInWithBluetoothOutput -> required(InputKind.BUILT_IN)
        InputSelection.PreferWired ->
            IosRoute.Port(inputs.firstOrNull { it.kind == InputKind.WIRED_HEADSET || it.kind == InputKind.USB })
        is InputSelection.Device -> inputs.firstOrNull { it.id == selection.id }
            ?.let { IosRoute.Port(it) }
            ?: IosRoute.Unavailable(RecorderError.InputUnavailable(null))
        is InputSelection.BluetoothHeadset ->
            required(InputKind.BLUETOOTH_SCO, InputKind.BLUETOOTH_HIGH_QUALITY, InputKind.BLUETOOTH_LE)
        else -> IosRoute.Port(null)
    }
}
