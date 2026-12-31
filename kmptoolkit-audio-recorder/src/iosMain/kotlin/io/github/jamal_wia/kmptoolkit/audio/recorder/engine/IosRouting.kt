@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.mayFallBack
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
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
    val playback: PlaybackPolicy = asked ?: PlaybackPolicy()
    val headset: InputSelection.BluetoothHeadset? = selection as? InputSelection.BluetoothHeadset
    // A followed headset may connect after the start: the session has to offer it from the beginning.
    val followed: InputSelection.ConnectedHeadset? = (selection as? InputSelection.ConnectedHeadset)
        ?.takeIf { HeadsetKind.BLUETOOTH in it.priority }
    return AudioSessionOptions(
        bluetoothHfp = headset != null || followed != null,
        // Output only, so it never takes the microphone of a headset that was not asked for.
        bluetoothA2dp = true,
        bluetoothHighQualityRecording = headset?.preferHighQuality == true || followed?.preferHighQuality == true,
        defaultToSpeaker = playback.builtInOutput == BuiltInOutput.LOUDSPEAKER,
        mixWithOthers = playback.otherApps == OtherAppsAudio.MIX,
        duckOthers = playback.otherApps == OtherAppsAudio.DUCK,
    )
}

/** The output kind of an `AVAudioSessionPort` output type. */
internal fun iosOutputKind(portType: String?): AudioOutputKind = when (portType) {
    AVAudioSessionPortBuiltInSpeaker -> AudioOutputKind.LOUDSPEAKER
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

/** [iosRoute] as the start of the recording bends it: what may fall back, and what must not. */
internal fun iosStartRoute(
    selection: InputSelection,
    start: InputStart?,
    inputs: List<AudioDeviceInfo>,
    inUse: String? = null,
): IosRoute {
    val route: IosRoute = iosRoute(selection, inputs, inUse)
    val absent: IosRoute = IosRoute.Unavailable(
        RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT)),
    )
    return when {
        route is IosRoute.Unavailable && selection is InputSelection.Device && start.mayFallBack -> IosRoute.Port(null)
        start !is InputStart.WaitOrFail -> route
        selection == InputSelection.PreferWired && route is IosRoute.Port && route.port == null -> absent
        selection is InputSelection.ConnectedHeadset &&
            inputs.none { port -> selection.priority.any { port.kind in it.ports() } } -> absent
        else -> route
    }
}

/** Picks the port among [inputs], which the system lists only after the session has the selection's options. */
internal fun iosRoute(
    selection: InputSelection,
    inputs: List<AudioDeviceInfo>,
    /** The port asked for last, of a followed headset that may stay. */
    inUse: String? = null,
): IosRoute {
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
        is InputSelection.ConnectedHeadset -> IosRoute.Port(
            // Never unavailable: without a headset the built-in microphone records.
            selection.staying(inputs, inUse)
                ?: selection.priority.firstNotNullOfOrNull { kind: HeadsetKind -> inputs.firstOrNull { it.kind in kind.ports() } }
                ?: inputs.firstOrNull { it.kind == InputKind.BUILT_IN },
        )
        else -> IosRoute.Port(null)
    }
}

/** The headset in use, while it is listed and the selection keeps it. */
private fun InputSelection.ConnectedHeadset.staying(
    inputs: List<AudioDeviceInfo>,
    inUse: String?,
): AudioDeviceInfo? {
    if (switching != HeadsetSwitching.STAY_WITH_CURRENT || inUse == null) return null
    return inputs.firstOrNull { port -> port.id.value == inUse && priority.any { port.kind in it.ports() } }
}

/** The port kinds of one kind of headset. */
internal fun HeadsetKind.ports(): Set<InputKind> = when (this) {
    HeadsetKind.WIRED -> setOf(InputKind.WIRED_HEADSET)
    HeadsetKind.USB -> setOf(InputKind.USB)
    HeadsetKind.BLUETOOTH -> setOf(InputKind.BLUETOOTH_SCO, InputKind.BLUETOOTH_HIGH_QUALITY, InputKind.BLUETOOTH_LE)
}
