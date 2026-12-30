@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioDeviceInfo as PlatformDeviceType
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.BluetoothCallMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.mayFallBack
import io.github.jamal_wia.kmptoolkit.audio.recorder.waitTimeout
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusedException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withTimeoutOrNull

/** How long the platform is given to name the routed device before the input is reported as [InputKind.OTHER]. */
internal val ROUTE_WAIT: Duration = 500.milliseconds

/** How long the Bluetooth call link is given to come up. */
internal val SCO_WAIT: Duration = 4.seconds

/**
 * When a followed headset whose link did not come up is asked for again, counted from each giving up: some links are
 * slower than [SCO_WAIT]. Bounded, because each attempt takes the call mode while it waits.
 */
internal val LINK_RETRY_DELAYS: List<Duration> = listOf(10.seconds, 30.seconds)

/** Input types that are no microphone. 28 is the echo reference, which has no public constant on older versions. */
private val NOT_MICROPHONES: Set<Int> = setOf(
    PlatformDeviceType.TYPE_FM,
    PlatformDeviceType.TYPE_FM_TUNER,
    PlatformDeviceType.TYPE_TV_TUNER,
    PlatformDeviceType.TYPE_TELEPHONY,
    PlatformDeviceType.TYPE_REMOTE_SUBMIX,
    28,
)

/** One device as the platform describes it; [type] is an `android.media.AudioDeviceInfo` type value. */
internal class PlatformDevice(
    val id: Int,
    val type: Int,
    val name: String?,
    val isSource: Boolean,
    val isSink: Boolean,
    val sampleRates: List<Int> = emptyList(),
    val maxChannelCount: Int? = null,
    /** Where a built-in microphone sits, as "bottom" or "back"; empty when the platform does not tell (API 28). */
    val address: String = "",
) {
    /** Whether an input of this type picks up sound; the platform also lists radio, telephony and loopback inputs. */
    val isMicrophone: Boolean
        get() = type !in NOT_MICROPHONES
    val kind: InputKind
        get() = when (type) {
            PlatformDeviceType.TYPE_BUILTIN_MIC -> InputKind.BUILT_IN
            PlatformDeviceType.TYPE_WIRED_HEADSET -> InputKind.WIRED_HEADSET
            PlatformDeviceType.TYPE_USB_DEVICE,
            PlatformDeviceType.TYPE_USB_HEADSET,
            PlatformDeviceType.TYPE_USB_ACCESSORY,
            -> InputKind.USB
            PlatformDeviceType.TYPE_BLUETOOTH_SCO -> InputKind.BLUETOOTH_SCO
            PlatformDeviceType.TYPE_BLE_HEADSET -> InputKind.BLUETOOTH_LE
            PlatformDeviceType.TYPE_LINE_ANALOG, PlatformDeviceType.TYPE_LINE_DIGITAL -> InputKind.LINE_IN
            else -> InputKind.OTHER
        }

    fun toPublic(): AudioDeviceInfo = AudioDeviceInfo(
        id = deviceIdOf(id),
        kind = kind,
        // Several built-in microphones carry one product name: the position tells them apart.
        name = if (kind == InputKind.BUILT_IN && address.isNotBlank()) listOfNotNull(name, "($address)")
            .joinToString(" ") else name,
        isInput = isSource,
        isOutput = isSink,
        sampleRates = sampleRates,
        maxChannelCount = maxChannelCount,
    )
}

/** The devices of the system and their changes. */
internal interface DeviceCatalog {
    fun inputs(): List<PlatformDevice>

    fun outputs(): List<PlatformDevice>

    /** Calls [onChange] after a device appeared or disappeared, until closed. */
    fun observe(onChange: () -> Unit): AutoCloseable
}

/** A Bluetooth route held on the platform until closed. */
internal interface BluetoothHold : AutoCloseable {
    /** Asks for the communication mode again, after the input was released for a while. */
    fun reassert()
}

/** The classic Bluetooth call link, below API 31. */
internal interface ScoLink : BluetoothHold {
    val connected: StateFlow<Boolean>
}

/** How far the platform has brought a requested communication device up. */
internal data class LinkState(
    /** The platform names the requested device as the communication device. */
    val routed: Boolean,
    /** The classic call link is up; only a classic Bluetooth headset tells. */
    val scoConnected: Boolean,
)

/** A requested communication device (API 31). The link behind it comes up after the request, not with it. */
internal interface CommunicationLink : BluetoothHold {
    val state: StateFlow<LinkState>
}

/** Everything Bluetooth microphones need from the platform. */
internal interface BluetoothPort {
    /** API 31: the devices a communication request may name. */
    fun communicationDevices(): List<PlatformDevice>

    /**
     * API 31: that communication device and, with [holdMode], the communication mode, both withdrawn on close. Throws
     * [CommunicationDeviceRefusedException].
     */
    fun request(deviceId: Int, holdMode: Boolean): CommunicationLink

    /** Below API 31: the SCO link and, with [holdMode], the communication mode, both withdrawn on close. */
    fun startSco(holdMode: Boolean): ScoLink
}

/** Picks and follows the microphone. */
internal class AndroidRouting(
    private val sdk: Int,
    private val devices: DeviceCatalog,
    private val bluetooth: BluetoothPort,
    /** Where a Bluetooth link of [InputSelection.ConnectedHeadset] is waited for. */
    private val linkContext: CoroutineContext = Dispatchers.Default,
    /** Whether a phone call rings or is under way: a link it takes is no lost headset. */
    private val isInCall: () -> Boolean = { false },
) : CaptureRouting {

    override fun support(selection: InputSelection, start: InputStart?): Support = when (selection) {
        InputSelection.SystemDefault -> Support.Supported
        InputSelection.PreferWired -> supportedIf(start !is InputStart.WaitOrFail || wired() != null)
        is InputSelection.ConnectedHeadset ->
            supportedIf(start !is InputStart.WaitOrFail || hasHeadset(selection.priority))
        InputSelection.BuiltIn, InputSelection.BuiltInWithBluetoothOutput -> supportedIf(builtIn() != null)
        is InputSelection.Device -> supportedIf(start.mayFallBack || deviceWithId(selection) != null)
        is InputSelection.BluetoothHeadset ->
            if (sdk >= 31) supportedIf(communicationHeadset() != null) else Support.Unknown
        else -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
    }

    override suspend fun open(
        selection: InputSelection,
        onLoss: InterruptionAction,
        wish: RouteWish?,
        start: InputStart?,
        reportsEveryLoss: Boolean,
    ): MicrophoneRoute {
        val timeout: Duration? = start.waitTimeout
        if (selection is InputSelection.ConnectedHeadset) return follow(selection, onLoss, wish, start)
        var held: BluetoothHold? = null
        val pinned: PlatformDevice? = when (selection) {
            InputSelection.SystemDefault -> null
            InputSelection.PreferWired -> wired() ?: if (start is InputStart.WaitOrFail) absent() else null
            InputSelection.BuiltIn, InputSelection.BuiltInWithBluetoothOutput -> builtIn() ?: absent()
            is InputSelection.Device -> deviceWithId(selection) ?: if (start.mayFallBack) null else unavailable(null)
            is InputSelection.BluetoothHeadset -> {
                val type: Int
                val holdMode: Boolean = selection.callMode == BluetoothCallMode.HOLD
                if (sdk >= 31) {
                    val headset: PlatformDevice = communicationHeadset() ?: absent()
                    type = headset.type
                    held = connectHeadset(headset, holdMode, timeout ?: SCO_WAIT)
                } else {
                    type = PlatformDeviceType.TYPE_BLUETOOTH_SCO
                    held = connectSco(holdMode, timeout ?: SCO_WAIT)
                }
                // The record is pinned to the input side of the same headset, when the platform lists one.
                devices.inputs().firstOrNull { it.type == type }
            }
            else -> unavailable(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        }
        return Route(selection, onLoss, reportsEveryLoss, pinned, held)
    }

    /** A followed headset: without a wait it never delays and never fails. */
    private suspend fun follow(
        selection: InputSelection.ConnectedHeadset,
        onLoss: InterruptionAction,
        wish: RouteWish?,
        start: InputStart?,
    ): MicrophoneRoute {
        val timeout: Duration? = start.waitTimeout
        val route = FollowingRoute(
            priority = selection.priority,
            stays = selection.switching == HeadsetSwitching.STAY_WITH_CURRENT,
            holdMode = selection.callMode == BluetoothCallMode.HOLD,
            sdk = sdk,
            devices = devices,
            bluetooth = bluetooth,
            builtIn = ::builtIn,
            wish = wish,
            linkContext = linkContext,
            onLoss = onLoss,
            firstWait = timeout ?: Duration.ZERO,
            isInCall = isInCall,
        )
        if (timeout == null) return route
        var ready = false
        try {
            route.awaitHeadset(timeout)
            if (start is InputStart.WaitOrFail && !route.recordsHeadset()) absent()
            ready = true
        } finally {
            // Also on cancellation: the link and the call mode are given back.
            if (!ready) route.close()
        }
        return route
    }

    private fun hasHeadset(priority: List<HeadsetKind>): Boolean {
        val inputs: List<PlatformDevice> = devices.inputs()
        return priority.any { kind: HeadsetKind ->
            when (kind) {
                HeadsetKind.WIRED -> inputs.any { it.type == PlatformDeviceType.TYPE_WIRED_HEADSET }
                HeadsetKind.USB -> inputs.any {
                    it.type == PlatformDeviceType.TYPE_USB_HEADSET || it.type == PlatformDeviceType.TYPE_USB_DEVICE
                }

                HeadsetKind.BLUETOOTH -> if (sdk >= 31) {
                    communicationHeadset() != null
                } else {
                    (devices.outputs() + inputs).any { it.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO }
                }
            }
        }
    }

    /**
     * Requests [headset] and waits for its link: until then the pinned input delivers silence, or the platform records
     * from the built-in microphone. Either signal alone is enough after the wait, so that a platform that never sends
     * one of them does not lose Bluetooth altogether. Without [holdMode] being routed says nothing about the link, so a
     * classic headset then needs its call link up.
     */
    private suspend fun connectHeadset(
        headset: PlatformDevice,
        holdMode: Boolean,
        timeout: Duration,
    ): CommunicationLink {
        val link: CommunicationLink = try {
            bluetooth.request(headset.id, holdMode)
        } catch (@Suppress("SwallowedException") refused: CommunicationDeviceRefusedException) {
            unavailable(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        }
        val classic: Boolean = headset.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO
        var up = false
        try {
            withTimeoutOrNull(timeout) { link.state.first { it.routed && (!classic || it.scoConnected) } }
            up = link.state.value.let {
                if (classic && !holdMode) it.scoConnected else it.routed || classic && it.scoConnected
            }
        } finally {
            if (!up) link.close()
        }
        if (!up) unavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        return link
    }

    private suspend fun connectSco(holdMode: Boolean, timeout: Duration): ScoLink {
        val link: ScoLink = bluetooth.startSco(holdMode)
        var connected = false
        try {
            connected = withTimeoutOrNull(timeout) { link.connected.first { it } } != null
        } finally {
            if (!connected) link.close()
        }
        if (!connected) unavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        return link
    }

    /** The bottom microphone where the platform says which it is: the first listed may be the camcorder one. */
    private fun builtIn(): PlatformDevice? {
        val microphones: List<PlatformDevice> =
            devices.inputs().filter { it.type == PlatformDeviceType.TYPE_BUILTIN_MIC }
        return microphones.firstOrNull { it.address == "bottom" } ?: microphones.firstOrNull()
    }

    private fun deviceWithId(selection: InputSelection.Device): PlatformDevice? =
        devices.inputs().firstOrNull { deviceIdOf(it.id) == selection.id }

    /** Wired headset first, then a USB headset, then any USB input. */
    private fun wired(): PlatformDevice? {
        val inputs: List<PlatformDevice> = devices.inputs()
        return listOf(
            PlatformDeviceType.TYPE_WIRED_HEADSET,
            PlatformDeviceType.TYPE_USB_HEADSET,
            PlatformDeviceType.TYPE_USB_DEVICE,
        ).firstNotNullOfOrNull { type -> inputs.firstOrNull { it.type == type } }
    }

    private fun communicationHeadset(): PlatformDevice? {
        val offered: List<PlatformDevice> = bluetooth.communicationDevices()
        return offered.firstOrNull { it.type == PlatformDeviceType.TYPE_BLE_HEADSET }
            ?: offered.firstOrNull { it.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO }
    }

    private fun supportedIf(present: Boolean): Support =
        if (present) Support.Supported else Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))

    private fun absent(): Nothing = unavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))

    private fun unavailable(reason: Unsupported?): Nothing =
        throw CaptureRefusedException(RecorderError.InputUnavailable(reason))

    private inner class Route(
        private val selection: InputSelection,
        private val onLoss: InterruptionAction,
        private val reportsEveryLoss: Boolean,
        pinned: PlatformDevice?,
        held: BluetoothHold?,
    ) : MicrophoneRoute {
        // Device and routing callbacks arrive on a platform thread; the cells are what they share with the engine.
        private val pinned: MutableStateFlow<PlatformDevice?> = MutableStateFlow(pinned)
        private val bound: MutableStateFlow<Binding?> = MutableStateFlow(null)

        // A loss that the recorder has to hear of and no binding has been told about yet, as during a released pause.
        private val lost: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val routed: MutableStateFlow<Int?> = MutableStateFlow(null)
        private val reported: MutableStateFlow<ActualInput?> = MutableStateFlow(null)
        private val held: MutableStateFlow<BluetoothHold?> = MutableStateFlow(held)
        private val observing: MutableStateFlow<AutoCloseable?> = MutableStateFlow(devices.observe(::onDevices))

        override fun bind(record: AudioRecordPort, emit: (EngineEvent) -> Unit) {
            val binding = Binding(record, emit)
            bound.value = binding
            val wanted: PlatformDevice? = pinned.value
            // A device that vanished between open and bind is refused by the platform: it is lost like any other.
            if (wanted != null && !record.setPreferredDevice(wanted.id)) lose(wanted)
            tellLoss()
            record.setRoutingListener(::onRouting)
        }

        override fun refresh(record: AudioRecordPort) {
            val binding: Binding = bound.value ?: return
            val previous: ActualInput = reported.value ?: return
            val device: PlatformDevice? = find(record.routedDeviceId) ?: pinned.value
            val input: ActualInput = if (device == null) {
                ActualInput(previous.device, previous.kind, record.deviceSampleRate)
            } else {
                describe(device, record)
            }
            report(binding, input)
        }

        /** Unpins [device] under the loss rule. False when another thread already did. */
        private fun lose(device: PlatformDevice): Boolean {
            if (!pinned.compareAndSet(device, null)) return false
            noteLoss()
            if (onLoss != InterruptionAction.STOP) {
                held.getAndUpdate { null }?.close()
                bound.value?.record?.setPreferredDevice(null)
            }
            return true
        }

        private fun noteLoss() {
            // A loss during a released pause ends a recording later, and pauses none that is paused already.
            if (onLoss == InterruptionAction.STOP ||
                onLoss == InterruptionAction.PAUSE && bound.value != null
            ) {
                lost.value = true
            }
        }

        // [bind] and a loss may run on different threads: each publishes its side first and then looks at the other's.
        private fun tellLoss() {
            val binding: Binding = bound.value ?: return
            if (lost.compareAndSet(expect = true, update = false)) binding.emit(EngineEvent.DeviceLost)
        }

        override suspend fun actualInput(record: AudioRecordPort): ActualInput {
            val known: PlatformDevice? = find(record.routedDeviceId) ?: pinned.value
            val device: PlatformDevice? = known
                ?: withTimeoutOrNull(ROUTE_WAIT) { find(routed.filterNotNull().first()) }
            return describe(device, record).also { reported.value = it }
        }

        override fun resumed() {
            held.value?.reassert()
        }

        override fun unbind() {
            bound.getAndUpdate { null }?.record?.setRoutingListener(null)
            routed.value = null
        }

        override fun close() {
            unbind()
            observing.getAndUpdate { null }?.close()
            held.getAndUpdate { null }?.close()
        }

        private fun onRouting() {
            val binding: Binding = bound.value ?: return
            val id: Int = binding.record.routedDeviceId ?: return
            routed.value = id
            find(id)?.let { report(binding, describe(it, binding.record)) }
        }

        private fun onDevices() {
            val current: PlatformDevice? = pinned.value
            if (current != null && devices.inputs().none { it.id == current.id }) {
                if (!lose(current)) return
                tellLoss()
                if (onLoss == InterruptionAction.STOP) return
                bound.value?.let { report(it, describe(find(it.record.routedDeviceId), it.record)) }
            }
            val binding: Binding? = bound.value
            if (pinned.value == null && reportsEveryLoss && onLoss != InterruptionAction.CONTINUE) {
                // The system chose what recorded: it is lost when it leaves.
                val recorded: AudioDeviceId? = reported.value?.device?.id
                if (recorded != null && devices.inputs().none { deviceIdOf(it.id) == recorded }) {
                    noteLoss()
                    tellLoss()
                    binding?.let { report(it, describe(find(it.record.routedDeviceId), it.record)) }
                }
            }
            // A preferred wired microphone is taken up whenever one is there.
            if (selection == InputSelection.PreferWired && pinned.value == null) {
                val arrived: PlatformDevice = wired() ?: return
                if (!pinned.compareAndSet(null, arrived)) return
                binding?.record?.setPreferredDevice(arrived.id)
                binding?.let { report(it, describe(arrived, it.record)) }
            }
        }

        private fun report(binding: Binding, input: ActualInput) {
            if (reported.getAndUpdate { input } != input) binding.emit(EngineEvent.InputChanged(input))
        }

        private fun find(id: Int?): PlatformDevice? =
            if (id == null) null else devices.inputs().firstOrNull { it.id == id }

        private fun describe(device: PlatformDevice?, record: AudioRecordPort): ActualInput =
            ActualInput(device?.toPublic(), device?.kind ?: InputKind.OTHER, record.deviceSampleRate)
    }

    private class Binding(val record: AudioRecordPort, val emit: (EngineEvent) -> Unit)
}
