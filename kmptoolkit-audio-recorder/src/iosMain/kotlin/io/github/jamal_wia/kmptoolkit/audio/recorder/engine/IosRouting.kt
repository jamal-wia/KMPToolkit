@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions

/** The session options a selection needs; they decide which ports the system offers at all. */
internal fun iosRouteOptions(selection: InputSelection): AudioSessionOptions = when (selection) {
    is InputSelection.BluetoothHeadset -> AudioSessionOptions(
        bluetoothHfp = true,
        bluetoothHighQualityRecording = selection.preferHighQuality,
    )
    InputSelection.BuiltInWithBluetoothOutput -> AudioSessionOptions(bluetoothA2dp = true)
    else -> AudioSessionOptions()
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
        is InputSelection.BluetoothHeadset -> required(InputKind.BLUETOOTH_SCO, InputKind.BLUETOOTH_HIGH_QUALITY)
        else -> IosRoute.Port(null)
    }
}
