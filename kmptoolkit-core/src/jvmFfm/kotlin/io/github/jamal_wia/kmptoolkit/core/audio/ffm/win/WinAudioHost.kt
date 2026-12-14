package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAacWriter
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStallWatch
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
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
 * Capture of the sound of one process tree is documented from the first build here (Windows Server 2022, Windows 11)
 * and works on Windows 10 from the second (2004), where only trying tells.
 */
private const val PROCESS_LOOPBACK_BUILD: Int = 20_348
private const val PROCESS_LOOPBACK_TRIED_BUILD: Int = 19_041

/** The rates the Media Foundation AAC encoder takes. */
private val AAC_RATES: List<Int> = listOf(44_100, 48_000)

/** The bytes per second it offers, for one or two channels. */
private val AAC_BYTE_RATES: List<Int> = listOf(12_000, 16_000, 20_000, 24_000)
private const val AAC_DEFAULT_BYTE_RATE: Int = 16_000

/** The host over the system's WASAPI, for the process. */
internal fun windowsAudioHost(): DesktopAudioHost = WinAudioHost(
    api = FfmWasapiApi(),
    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    processId = ProcessHandle.current().pid(),
)

/**
 * [DesktopAudioHost] over WASAPI in shared mode: MMDevice for devices, event-driven audio clients for the microphone
 * and playback, loopback and process loopback for the machine's own sound, the voice capture DSP for echo cancellation,
 * noise suppression and gain control, and Media Foundation for AAC.
 *
 * Capture runs at the device's mix rate; playback and voice processing take the rate asked for. Device changes are
 * polled, not listened for.
 */
internal class WinAudioHost(
    private val api: WasapiApi,
    private val scope: CoroutineScope,
    private val processId: Long,
    private val pollInterval: Duration = 2.seconds,
) : DesktopAudioHost {

    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.NATIVE_WINDOWS

    /** [StateFlow.value] is read from the system each time; a collector gets the changes, looked for every interval. */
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

    private fun readDevices(): List<DesktopDevice> = api.endpoints().map { it.device }

    // Windows has no voice isolation that an application can ask for.
    override fun voiceFeatures(deviceId: String?): Set<DesktopVoiceFeature> =
        if (api.hasVoiceCapture()) {
            setOf(
                DesktopVoiceFeature.NOISE_SUPPRESSION,
                DesktopVoiceFeature.ECHO_CANCELLATION,
                DesktopVoiceFeature.GAIN_CONTROL,
            )
        } else {
            emptySet()
        }

    /** The privacy switches of the system; there is no prompt, so [requestPermission] only reads them again. */
    override fun permission(): DesktopPermission = api.microphonePermission()

    override fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport = when {
        target is DesktopDeviceAudioTarget.OtherProcess && !target.includeChildren ->
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT)

        target == DesktopDeviceAudioTarget.WholeSystem || api.osBuild() >= PROCESS_LOOPBACK_BUILD ->
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.SUPPORTED)

        // The version is what would do for certain, told when the try fails.
        api.osBuild() >= PROCESS_LOOPBACK_TRIED_BUILD ->
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.UNKNOWN, "10.0.$PROCESS_LOOPBACK_BUILD")

        else -> DesktopDeviceAudioSupport(
            DesktopDeviceAudioSupport.Status.OS_VERSION_TOO_OLD,
            "10.0.$PROCESS_LOOPBACK_TRIED_BUILD",
        )
    }

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream {
        // A conversation takes the devices the user chose for calls.
        val calls: Boolean = request.voice.isNotEmpty()
        val first: WinEndpoint = endpoint(request.deviceId, input = true, calls)
        val route = WinRoute(
            follow(request.deviceId, input = true, calls),
            first.device.id,
            keeps = DesktopVoiceFeature.ECHO_CANCELLATION in request.voice,
            announce = announce(request.deviceId, first, input = true, calls),
        ) { id, keep, signal ->
            openMicrophone(known(id, first, input = true), request, keep, signal)
        }
        return WinCaptureStream(
            api, route, ::watch, request.framesPerBuffer, counts = true, sink,
            deviceSampleRate = first.mixRate, deviceChannelCount = first.mixChannels,
        )
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        val calls: Boolean = request.voice.isNotEmpty()
        val first: WinEndpoint = endpoint(request.deviceId, input = false, calls)
        val route = WinRoute(
            follow(request.deviceId, input = false, calls),
            first.device.id,
            announce = announce(request.deviceId, first, input = false, calls),
        ) { id, _, signal ->
            val spec = WinClientSpec(
                source = WinSource.Endpoint(id ?: first.device.id),
                input = false,
                sampleRate = request.format.sampleRate,
                channelCount = request.format.channelCount,
                bufferFrames = maxOf(request.framesPerBuffer * 3, request.format.sampleRate / 25),
                conversation = calls,
            )
            WinOpened(api.openRender(spec, signal))
        }
        return WinRenderStream(api, route, ::watch, request.framesPerBuffer, source)
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream {
        val route: WinRoute<WinCaptureClient> = when (target) {
            DesktopDeviceAudioTarget.WholeSystem -> systemRoute(request)
            DesktopDeviceAudioTarget.OwnProcess -> processRoute(processId, request)
            is DesktopDeviceAudioTarget.OtherProcess -> {
                // Process loopback takes a process with its whole tree; there is no mode for one process alone.
                if (!target.includeChildren) throw DesktopAudioException(DesktopAudioError.PLATFORM_CANNOT)
                processRoute(target.pid, request)
            }
        }
        // What the captured audio is mixed in: the named output, or the default one.
        val output: WinEndpoint? = (request.deviceId ?: api.defaultEndpointId(false))
            ?.let { api.endpoint(it, input = false) }
        return WinCaptureStream(
            api, route, ::watch, request.framesPerBuffer, counts = false, sink,
            deviceSampleRate = output?.mixRate, deviceChannelCount = output?.mixChannels,
            // A process loopback gives nothing while the process plays nothing; the whole system's has its keeper.
            silenceClock = if (target == DesktopDeviceAudioTarget.WholeSystem) null else api::nanoTime,
        )
    }

    private fun systemRoute(request: DesktopStreamRequest): WinRoute<WinCaptureClient> {
        val first: WinEndpoint = endpoint(request.deviceId, input = false)
        return WinRoute(follow(request.deviceId, input = false), first.device.id, keeps = true) { id, keep, signal ->
            val output: WinEndpoint = known(id, first, input = false)
            // The system converts to the requested rate; a later output keeps the format of the first client.
            val rate: Int = keep?.sampleRate ?: request.format.sampleRate
            val spec = WinClientSpec(
                source = WinSource.Endpoint(output.device.id, loopback = true),
                input = true,
                sampleRate = rate,
                channelCount = keep?.channelCount ?: minOf(request.format.channelCount, output.mixChannels),
                bufferFrames = rate / 2,
            )
            val client: WinCaptureClient = api.openCapture(spec, signal)
            WinOpened(client, WinKeeper(target = { output.device.id }, open = { silentPlayback(output) }))
        }
    }

    private fun processRoute(pid: Long, request: DesktopStreamRequest): WinRoute<WinCaptureClient> {
        val build: Int = api.osBuild()
        if (build < PROCESS_LOOPBACK_TRIED_BUILD) throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)
        // The system mixes a process tree into whatever format is asked.
        val rate: Int = request.format.sampleRate
        // A silent playback of our own keeps our process tree audible to the loopback; another one is filled with zeros.
        val own: Boolean = pid == processId
        return WinRoute(follow = null, initial = null, keeps = own) { _, _, signal ->
            val spec = WinClientSpec(
                source = WinSource.Process(pid),
                input = true,
                sampleRate = rate,
                channelCount = request.format.channelCount,
                bufferFrames = rate / 2,
            )
            val client: WinCaptureClient = try {
                api.openCapture(spec, signal)
            } catch (error: DesktopAudioException) {
                // Only these two say that the system has no such capture; a dead process or a refusal keeps its reason.
                val missing: Boolean = error.platformCode == hresult(E_NOTIMPL) ||
                    error.platformCode == hresult(REGDB_E_CLASSNOTREG)
                if (build >= PROCESS_LOOPBACK_BUILD || !missing) throw error
                throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME, error, error.platformCode)
            }
            WinOpened(client, if (own) outputKeeper() else null)
        }
    }

    /** A silent playback on the default output, the one for [calls] for a conversation, moving with it. */
    private fun outputKeeper(calls: Boolean = false): WinKeeper = WinKeeper(
        target = { api.defaultEndpointId(false, calls) },
        open = { id -> api.endpoint(id, input = false)?.let(::silentPlayback) },
    )

    private fun openMicrophone(
        input: WinEndpoint,
        request: DesktopStreamRequest,
        keep: WinClient?,
        signal: WinSignal,
    ): WinOpened<WinCaptureClient> {
        val voice: Set<DesktopVoiceFeature> = request.voice
        // The system converts from the device's rate; a later client keeps the format of the first.
        val rate: Int = keep?.sampleRate ?: when {
            voice.isEmpty() -> request.format.sampleRate
            request.format.sampleRate in VOICE_RATES -> request.format.sampleRate
            else -> 16_000
        }
        val channels: Int = keep?.channelCount
            ?: if (voice.isEmpty()) minOf(request.format.channelCount, input.mixChannels) else 1
        val spec = WinClientSpec(
            source = WinSource.Endpoint(input.device.id),
            input = true,
            sampleRate = rate,
            channelCount = channels,
            bufferFrames = rate / 2,
            voice = voice,
            conversation = voice.isNotEmpty(),
            raw = voice.isEmpty(),
        )
        val client: WinCaptureClient = api.openCapture(spec, signal)
        if (DesktopVoiceFeature.ECHO_CANCELLATION !in voice) return WinOpened(client)
        // The canceller listens to the default output, so the silence plays there.
        return WinOpened(client, outputKeeper(calls = true), followsKeeper = true)
    }

    /** A playback on [output] at its mix format, `null` when it cannot be opened. */
    private fun silentPlayback(output: WinEndpoint): WinRenderClient? = try {
        api.openRender(
            WinClientSpec(
                source = WinSource.Endpoint(output.device.id),
                input = false,
                sampleRate = output.mixRate,
                channelCount = output.mixChannels,
                bufferFrames = output.mixRate / 2,
            ),
            signal = null,
        )
    } catch (_: DesktopAudioException) {
        null
    }

    private fun known(id: String?, first: WinEndpoint, input: Boolean): WinEndpoint =
        if (id == null || id == first.device.id) {
            first
        } else {
            api.endpoint(id, input) ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        }

    private fun endpoint(named: String?, input: Boolean, calls: Boolean = false): WinEndpoint {
        val id: String? = named ?: api.defaultEndpointId(input, calls)
        return id?.let { api.endpoint(it, input) } ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
    }

    private fun follow(named: String?, input: Boolean, calls: Boolean = false): WinFollow? = if (named == null) {
        WinFollow(defaultId = { api.defaultEndpointId(input, calls) }, describe = { api.endpoint(it, input) })
    } else {
        null
    }

    // Everyone else is told the plain default, so a conversation on another device says which it took.
    private fun announce(named: String?, first: WinEndpoint, input: Boolean, calls: Boolean): () -> DesktopDevice? = {
        val other: Boolean = named == null && calls && api.defaultEndpointId(input) != first.device.id
        if (other) first.device else null
    }

    private fun watch(present: () -> Boolean): DesktopStallWatch = DesktopStallWatch(scope, present = present)

    override fun aacAvailable(): Boolean = api.hasAacEncoder()

    override fun createAacWriter(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): DesktopAacWriter {
        if (sampleRate !in AAC_RATES || channelCount !in 1..2) {
            throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT)
        }
        val wanted: Int = bitRate?.div(Byte.SIZE_BITS) ?: AAC_DEFAULT_BYTE_RATE
        val offered: Int = AAC_BYTE_RATES.minBy { kotlin.math.abs(it - wanted) }
        return WinAacWriter(api.createAacFile(path, sampleRate, channelCount, offered), channelCount)
    }
}

/** Guards an AAC file against use after it was finished. */
private class WinAacWriter(private val file: WinAacFile, private val channelCount: Int) : DesktopAacWriter {
    private var finished: Boolean = false

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        require(offset >= 0 && frames >= 0 && offset + frames * channelCount <= samples.size) {
            "$frames frames at $offset do not fit ${samples.size} samples"
        }
        if (finished) throw DesktopAudioException(DesktopAudioError.FAILED)
        if (frames > 0) check(file.write(samples, offset, frames))
    }

    override fun finish() {
        if (finished) return
        finished = true
        check(file.close())
    }

    private fun check(status: Int) {
        if (status < 0) {
            throw DesktopAudioException(DesktopAudioError.FAILED, platformCode = status.toLong() and 0xFFFFFFFFL)
        }
    }
}
