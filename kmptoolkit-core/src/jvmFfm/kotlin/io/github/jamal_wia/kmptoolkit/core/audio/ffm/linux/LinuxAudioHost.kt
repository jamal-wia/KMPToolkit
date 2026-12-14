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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The host over the PulseAudio client library, for the process.
 *
 * @throws DesktopAudioException when no sound server answers, so that the Java Sound host serves instead.
 * @throws NoSuchElementException or [IllegalArgumentException] when the library is missing.
 */
internal fun linuxAudioHost(): DesktopAudioHost {
    val api = FfmPulseApi()
    val first: PulseSnapshot = api.snapshot()
    return LinuxAudioHost(api, CoroutineScope(SupervisorJob() + Dispatchers.IO), first = first)
}

private const val MONITOR_FRAGMENT_MILLIS: Int = 150

/**
 * [DesktopAudioHost] over PulseAudio: sources and sinks as devices, the monitor of the default sink as the sound of the
 * machine. The server converts to the rate and channel count asked for. It offers no per-application capture and no
 * voice processing, and it has no AAC encoder.
 *
 * The server is asked for its devices every [pollInterval] on [scope]; [devices] answers from the last answer, so
 * reading it costs no round-trip, and a query that fails keeps the list.
 */
internal class LinuxAudioHost(
    private val api: PulseApi,
    private val scope: CoroutineScope,
    private val nanoTime: () -> Long = System::nanoTime,
    private val pollInterval: Duration = 2.seconds,
    first: PulseSnapshot? = null,
    private val defaultName: String = programName(),
) : DesktopAudioHost {

    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.NATIVE_LINUX

    private val known: MutableStateFlow<PulseSnapshot> =
        MutableStateFlow(first ?: snapshotOrNull() ?: PulseSnapshot(emptyList(), null, null))

    private val listed: MutableStateFlow<List<DesktopDevice>> = MutableStateFlow(known.value.devices())

    override val devices: StateFlow<List<DesktopDevice>> = listed.asStateFlow()

    init {
        scope.launch {
            while (true) {
                delay(pollInterval)
                snapshotOrNull()?.let(::learn)
            }
        }
    }

    private fun learn(snapshot: PulseSnapshot) {
        known.value = snapshot
        listed.value = snapshot.devices()
    }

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
        val node: String? = request.deviceId ?: known.value.defaultSource
        val route = route(request, capture = true, node = node)
        return capture(route, node, request.framesPerBuffer, sink)
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        requireNode(request.deviceId, isSink = true)
        // A server that remembered another output for this application connects there without being asked.
        val expected: String? = if (request.deviceId == null) known.value.defaultSink else null
        val route = route(request, capture = false, expected = expected)
        return LinuxRenderStream(
            api, route, ::watch, ::describe, nanoTime, request.framesPerBuffer, source,
        ).open()
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream {
        if (target != DesktopDeviceAudioTarget.WholeSystem) {
            // The platform cannot, as deviceAudioSupport says; the error values have no word for that.
            throw DesktopAudioException(DesktopAudioError.FAILED)
        }
        val now: PulseSnapshot = api.snapshot()
        // The recording follows what is known, so that has to be as new as the node it starts on.
        learn(now)
        val monitor: String = now.defaultMonitor()
            ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        // The server does not move a monitor recording with the default output, so the host does.
        val route = Route(
            spec(
                request, capture = true, monitor, pinned = true, layout = layoutOf(request, monitor),
                // What a monitor is asked for drives its output: small fragments would wake the whole machine.
                fragmentFrames = maxOf(request.framesPerBuffer, request.format.sampleRate * MONITOR_FRAGMENT_MILLIS / 1000),
            ),
            follow = { known.value.defaultMonitor() },
            // An idle output may send nothing at all: that is not a loss while its monitor exists.
            mayBeSilent = { node -> known.value.nodes.any { it.name == node } },
        )
        return capture(route, monitor, request.framesPerBuffer, sink)
    }

    /** The server converts; what [node] itself runs at is told beside the stream. */
    private fun capture(route: Route, node: String?, framesPerBuffer: Int, sink: DesktopCaptureSink): LinuxCaptureStream {
        val hardware: PulseNode? = known.value.nodes.firstOrNull { it.name == node }
        return LinuxCaptureStream(
            api, route, ::watch, ::describe, nanoTime, framesPerBuffer, sink,
            deviceSampleRate = hardware?.sampleRate?.takeIf { it > 0 },
            deviceChannelCount = hardware?.channelCount?.takeIf { it > 0 },
        ).open()
    }

    private fun kindOf(node: String): DesktopDeviceKind? =
        known.value.devices().firstOrNull { it.id == node }?.kind

    private fun watch(present: () -> Boolean): DesktopStallWatch = DesktopStallWatch(scope, present = present)

    /** From what is already known: this runs on a stream thread. */
    private fun describe(node: String, capture: Boolean, fresh: PulseNode?): DesktopDevice {
        val snapshot: PulseSnapshot = known.value
        val seen: PulseSnapshot =
            if (fresh == null) snapshot else PulseSnapshot(listOf(fresh), snapshot.defaultSink, snapshot.defaultSource)
        return seen.devices().firstOrNull { it.id == node } ?: DesktopDevice(
            id = node,
            name = snapshot.nodes.firstOrNull { it.name == node }?.description ?: node,
            isInput = capture,
            isOutput = !capture,
        )
    }

    /** A named device pins the stream to it: it ends once that node is no longer listed. */
    private fun route(
        request: DesktopStreamRequest,
        capture: Boolean,
        node: String? = null,
        expected: String? = null,
    ): Route {
        val name: String? = request.deviceId
        return Route(
            spec(request, capture, name, pinned = name != null, layout = node?.let { layoutOf(request, it) }),
            expected = expected,
            kindOf = ::kindOf,
            gone = { name != null && known.value.nodes.none { it.name == name } },
        )
    }

    private fun requireNode(name: String?, isSink: Boolean) {
        if (name == null) return
        val now: PulseSnapshot = api.snapshot()
        // [route] looks for the node in what is known, so that has to know it.
        learn(now)
        val found: Boolean = now.nodes.any { it.name == name && it.isSink == isSink && !it.isMonitor }
        if (!found) throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
    }

    /**
     * A recording of more than two channels takes the channels of its node as they are, however many it has, and the
     * recorder converts: the server's own layouts stop at six channels and mix the inputs of an interface into each
     * other.
     */
    private fun layoutOf(request: DesktopStreamRequest, node: String): PulseNode? =
        known.value.nodes.firstOrNull { it.name == node }
            ?.takeIf { request.format.channelCount > 2 && it.channelCount > 0 }

    private fun spec(
        request: DesktopStreamRequest,
        capture: Boolean,
        device: String?,
        pinned: Boolean,
        layout: PulseNode? = null,
        fragmentFrames: Int = request.framesPerBuffer,
    ) = PulseStreamSpec(
            capture = capture,
            device = device,
            pinned = pinned,
            sampleRate = request.format.sampleRate,
            channelCount = layout?.channelCount ?: request.format.channelCount,
            channelMap = layout?.channelMap?.takeIf { it.size > 2 && it.size == layout.channelCount },
            fragmentFrames = fragmentFrames,
            framesPerBuffer = request.framesPerBuffer,
            name = request.applicationName?.takeIf { it.isNotBlank() } ?: defaultName,
            // What makes the desktop pause or lower music during a conversation.
            role = if (!capture && request.voice.isNotEmpty()) "phone" else null,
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

/**
 * A headphone jack of a laptop or desktop is a port of the built-in card, not a node of its own, so the port in use
 * tells what is plugged in. A port stays in use with its jack empty when there is nothing to switch to; an output whose
 * hardware cannot say whether anything is plugged in may as well be heard on a speaker.
 */
private fun PulseNode.kind(): DesktopDeviceKind {
    val jack: Boolean = hasPort("headphone", "headset")
    return when {
        bus == "bluetooth" -> DesktopDeviceKind.BLUETOOTH
        bus == "usb" -> DesktopDeviceKind.USB
        jack && portAvailable != PORT_AVAILABLE_NO ->
            if (isSink && portAvailable == PORT_AVAILABLE_UNKNOWN) {
                DesktopDeviceKind.UNKNOWN
            } else {
                DesktopDeviceKind.WIRED
            }
        hasPort("linein", "line-in", "[in] line") -> DesktopDeviceKind.LINE_IN
        deviceClass == "abstract" -> DesktopDeviceKind.VIRTUAL
        !jack && (formFactor == "headset" || formFactor == "headphone") -> DesktopDeviceKind.WIRED
        bus == "pci" || bus == "isa" || formFactor == "internal" -> DesktopDeviceKind.BUILT_IN
        else -> DesktopDeviceKind.UNKNOWN
    }
}

private fun PulseNode.hasPort(vararg words: String): Boolean =
    activePort != null && words.any { activePort.contains(it, ignoreCase = true) }
