package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStallWatch
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/**
 * The host over the PulseAudio client library, for the process.
 *
 * @throws DesktopAudioException when no sound server answers, so that the Java Sound host serves instead.
 * @throws NoSuchElementException or [IllegalArgumentException] when the library is missing.
 */
internal fun linuxAudioHost(): DesktopAudioHost {
    val api = FfmPulseApi()
    api.snapshot()
    return LinuxAudioHost(api, CoroutineScope(SupervisorJob() + Dispatchers.IO))
}

/**
 * [DesktopAudioHost] over PulseAudio: sources and sinks as devices, the monitor of the default sink as the sound of the
 * machine. The server converts to the rate and channel count asked for. It offers no per-application capture and no
 * voice processing, and it has no AAC encoder. Device changes are polled.
 */
internal class LinuxAudioHost(
    private val api: PulseApi,
    private val scope: CoroutineScope,
    private val nanoTime: () -> Long = System::nanoTime,
    private val pollInterval: Duration = 2.seconds,
) : DesktopAudioHost {

    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.NATIVE_LINUX

    /** [StateFlow.value] is asked from the server each time; a collector gets the changes, looked for every interval. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val devices: StateFlow<List<DesktopDevice>> = object : StateFlow<List<DesktopDevice>> {
        override val value: List<DesktopDevice> get() = readDevices()

        override val replayCache: List<List<DesktopDevice>> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<DesktopDevice>>): Nothing {
            flow {
                while (true) {
                    emit(readDevices())
                    delay(pollInterval)
                }
            }.distinctUntilChanged().collect(collector)
            error("the device list never ends")
        }
    }

    private fun readDevices(): List<DesktopDevice> = snapshotOrNull()?.devices().orEmpty()

    private fun snapshotOrNull(): PulseSnapshot? = try {
        api.snapshot()
    } catch (_: DesktopAudioException) {
        null
    }

    override fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport =
        DesktopDeviceAudioSupport(
            if (target == DesktopDeviceAudioTarget.WholeSystem) {
                DesktopDeviceAudioSupport.Status.SUPPORTED
            } else {
                DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT
            },
        )

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream {
        requireNode(request.deviceId, isSink = false)
        val route = Route(spec(request, capture = true, request.deviceId, pinned = request.deviceId != null))
        return LinuxCaptureStream(api, route, ::watch, nanoTime, request.framesPerBuffer, sink).open()
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        requireNode(request.deviceId, isSink = true)
        val route = Route(spec(request, capture = false, request.deviceId, pinned = request.deviceId != null))
        return LinuxRenderStream(api, route, ::watch, request.framesPerBuffer, source).open()
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream {
        if (target != DesktopDeviceAudioTarget.WholeSystem) {
            throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)
        }
        val monitor: String = api.snapshot().defaultMonitor()
            ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        // The server does not move a monitor recording with the default output, so the host does.
        val route = Route(spec(request, capture = true, monitor, pinned = true)) { snapshotOrNull()?.defaultMonitor() }
        return LinuxCaptureStream(api, route, ::watch, nanoTime, request.framesPerBuffer, sink).open()
    }

    private fun watch(present: () -> Boolean): DesktopStallWatch = DesktopStallWatch(scope, present = present)

    private fun requireNode(name: String?, isSink: Boolean) {
        if (name == null) return
        val found: Boolean = api.snapshot().nodes.any { it.name == name && it.isSink == isSink && !it.isMonitor }
        if (!found) throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
    }

    private fun spec(request: DesktopStreamRequest, capture: Boolean, device: String?, pinned: Boolean) =
        PulseStreamSpec(
            capture = capture,
            device = device,
            pinned = pinned,
            sampleRate = request.format.sampleRate,
            channelCount = request.format.channelCount,
            framesPerBuffer = request.framesPerBuffer,
        )
}

internal fun PulseSnapshot.defaultMonitor(): String? =
    nodes.firstOrNull { it.isSink && it.name == defaultSink }?.monitorName

/** The microphones and outputs; monitors are the sound of the machine, not devices. */
internal fun PulseSnapshot.devices(): List<DesktopDevice> = nodes.filterNot { it.isMonitor }.map { node ->
    DesktopDevice(
        id = node.name,
        name = node.description,
        isInput = !node.isSink,
        isOutput = node.isSink,
        kind = node.kind(),
        isDefaultInput = !node.isSink && node.name == defaultSource,
        isDefaultOutput = node.isSink && node.name == defaultSink,
        sampleRates = listOf(node.sampleRate).filter { it > 0 },
        maxChannelCount = node.channelCount.takeIf { it > 0 },
    )
}

private fun PulseNode.kind(): DesktopDeviceKind = when {
    bus == "bluetooth" -> DesktopDeviceKind.BLUETOOTH
    bus == "usb" -> DesktopDeviceKind.USB
    deviceClass == "abstract" -> DesktopDeviceKind.VIRTUAL
    formFactor == "headset" || formFactor == "headphone" -> DesktopDeviceKind.WIRED
    bus == "pci" || bus == "isa" || formFactor == "internal" -> DesktopDeviceKind.BUILT_IN
    else -> DesktopDeviceKind.UNKNOWN
}
