package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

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
import kotlin.coroutines.resume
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
import kotlinx.coroutines.suspendCancellableCoroutine

/** Process taps exist from macOS 14.2. */
private const val TAP_MAJOR: Int = 14
private const val TAP_MINOR: Int = 2

private const val MICROPHONE_USAGE: String = "NSMicrophoneUsageDescription"
private const val AUDIO_CAPTURE_USAGE: String = "NSAudioCaptureUsageDescription"

/** The host over the system's CoreAudio, for the process. */
internal fun macAudioHost(): DesktopAudioHost = MacAudioHost(
    api = FfmCoreAudioApi(),
    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    osVersion = System.getProperty("os.version").orEmpty(),
)

/**
 * [DesktopAudioHost] over CoreAudio: the HAL for devices, output units for the microphone and playback, the
 * voice-processing unit for noise suppression, echo cancellation and gain control, a process tap for the machine's own
 * sound and `ExtAudioFile` for AAC.
 *
 * The HAL unit captures at the device's own rate only, so capture is converted to the rate asked for by the system's
 * `AudioConverter` on the stream's delivery thread; [DesktopCaptureStream.deviceSampleRate] tells the device's rate.
 * Playback and voice processing take the rate asked for. Device changes are polled, not listened for.
 */
internal class MacAudioHost(
    private val api: CoreAudioApi,
    private val scope: CoroutineScope,
    private val osVersion: String,
    private val pollInterval: Duration = 2.seconds,
) : DesktopAudioHost {

    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.NATIVE_MACOS

    private val pair: VoicePair = VoicePair()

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

    private fun described(): List<MacDevice> = api.deviceHandles().mapNotNull(api::describe).filterNot { it.hidden }

    private fun readDevices(): List<DesktopDevice> = described().map { it.device }

    // The voice-processing unit offers them on any input.
    override fun voiceFeatures(deviceId: String?): Set<DesktopVoiceFeature> = setOf(
        DesktopVoiceFeature.NOISE_SUPPRESSION,
        DesktopVoiceFeature.ECHO_CANCELLATION,
        DesktopVoiceFeature.GAIN_CONTROL,
    )

    // The unit's echo cancellation and noise suppression are one switch, which gain control needs on as well.
    override fun offersVoiceCombination(deviceId: String?, features: Set<DesktopVoiceFeature>): Boolean =
        features.isEmpty() || DesktopVoiceFeature.NOISE_SUPPRESSION in features &&
            DesktopVoiceFeature.ECHO_CANCELLATION in features

    override fun permission(): DesktopPermission = when (api.microphoneAuthorization()) {
        // Asking would end the process, so this application cannot be granted it.
        AUTHORIZATION_NOT_DETERMINED ->
            if (api.lacksUsageDescription(MICROPHONE_USAGE)) DesktopPermission.DENIED
            else DesktopPermission.NOT_DETERMINED
        AUTHORIZATION_RESTRICTED, AUTHORIZATION_DENIED -> DesktopPermission.DENIED
        AUTHORIZATION_AUTHORIZED -> DesktopPermission.GRANTED
        else -> DesktopPermission.UNKNOWN
    }

    /**
     * Shows the system prompt when the user was not asked yet. The application that is responsible for the process must
     * name `NSMicrophoneUsageDescription` in its `Info.plist`: macOS ends a process that asks without it. A packaged
     * application without it is answered [DesktopPermission.DENIED] and nothing is asked; a JVM that is not packaged
     * asks, because the responsible terminal or IDE cannot be read.
     */
    override suspend fun requestPermission(): DesktopPermission {
        if (permission() != DesktopPermission.NOT_DETERMINED) return permission()
        suspendCancellableCoroutine { continuation ->
            api.requestMicrophone { if (continuation.isActive) continuation.resume(Unit) }
        }
        return permission()
    }

    override fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport =
        if (withChildren(target)) {
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT)
        } else if (hasTaps()) {
            // Whether the user allows system audio recording cannot be asked; a refusal delivers zeros.
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.UNKNOWN)
        } else {
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.OS_VERSION_TOO_OLD, "$TAP_MAJOR.$TAP_MINOR")
        }

    // A process tap takes the one process it names; there is no tap that follows its children.
    private fun withChildren(target: DesktopDeviceAudioTarget): Boolean =
        target is DesktopDeviceAudioTarget.OtherProcess && target.includeChildren

    private fun hasTaps(): Boolean {
        val parts: List<Int> = osVersion.split('.').map { it.toIntOrNull() ?: 0 }
        val major: Int = parts.getOrElse(0) { 0 }
        return major > TAP_MAJOR || major == TAP_MAJOR && parts.getOrElse(1) { 0 } >= TAP_MINOR
    }

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream {
        // Opening the input asks the user as well.
        requireDescriptionToAsk()
        val paired: VoicePair? = pair.takeIf { request.voice.isNotEmpty() && !it.hasCapture }
        val route: Route = route(request, input = true, paired)
        val hardware: MacDevice? = api.describe(route.initial)
        return MacCaptureStream(
            api, route, ::watch, request.framesPerBuffer, sink, paired,
            deviceSampleRate = hardware?.nominalRate?.takeIf { it > 0 },
            deviceChannelCount = hardware?.inputChannels?.takeIf { it > 0 },
            outputRate = request.format.sampleRate,
            hardware = api::describe,
        ).open()
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        val paired: VoicePair? = pair.takeIf { request.voice.isNotEmpty() && !it.hasRender }
        val route: Route = route(request, input = false, paired)
        return MacRenderStream(api, route, ::watch, request.framesPerBuffer, source, paired).open()
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream {
        if (withChildren(target)) throw DesktopAudioException(DesktopAudioError.PLATFORM_CANNOT)
        if (!hasTaps()) throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)
        if (api.lacksUsageDescription(AUDIO_CAPTURE_USAGE)) {
            throw DesktopAudioException(DesktopAudioError.PERMISSION_DENIED)
        }
        // The tap runs on an aggregate over the default output, which can be pulled out and takes the tap with it, so
        // the stream follows the output and is watched like a microphone. It delivers zeros while nothing plays.
        val tap = Route(
            follow = { defaultDevice(input = false) },
            initial = api.defaultDevice(input = false),
            open = { _, io -> api.openTap(target, io) },
            stale = { unit, _ -> !unit.serves },
        )
        return MacCaptureStream(
            api, tap, ::watch, request.framesPerBuffer, sink,
            outputRate = request.format.sampleRate,
            reportsRoute = false,
        ).open()
    }

    override fun createAacWriter(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): DesktopAacWriter {
        val file: MacAacFile = api.createAacFile(path, sampleRate, channelCount, bitRate)
        return MacAacWriter(file, channelCount)
    }

    private fun requireDescriptionToAsk() {
        if (api.microphoneAuthorization() == AUTHORIZATION_NOT_DETERMINED &&
            api.lacksUsageDescription(MICROPHONE_USAGE)
        ) {
            throw DesktopAudioException(DesktopAudioError.PERMISSION_DENIED)
        }
    }

    private fun watch(present: () -> Boolean): DesktopStallWatch = DesktopStallWatch(scope, present = present)

    private fun route(request: DesktopStreamRequest, input: Boolean, paired: VoicePair?): Route {
        val named: String? = request.deviceId
        // A device that is gone and back has another handle and the same UID, so a named one is looked up again.
        val current: () -> MacDevice? = if (named == null) {
            { defaultDevice(input) }
        } else {
            {
                described().firstOrNull {
                    it.device.id == named && if (input) it.device.isInput else it.device.isOutput
                }
            }
        }
        val first: MacDevice = current() ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        val voice: Boolean = input && request.voice.isNotEmpty()
        return Route(
            follow = current,
            initial = first.handle,
            open = { handle, io -> open(request, input, handle, io, paired) },
            stale = { unit, device ->
                if (voice) {
                    unit.echoDevice != api.defaultDevice(input = false)
                } else {
                    input && changedUnder(unit, request, device)
                }
            },
            exclusive = voice,
        )
    }

    /** Whether the device now runs at another rate or channel count than [unit] was opened for. */
    private fun changedUnder(unit: MacUnit, request: DesktopStreamRequest, handle: Int): Boolean {
        if (request.voice.isNotEmpty()) return false
        val rate: Int = rateFor(handle, request, input = true)
        return rate != unit.sampleRate || channelsFor(handle, request, input = true) != unit.channelCount
    }

    private fun open(
        request: DesktopStreamRequest,
        input: Boolean,
        handle: Int,
        io: MacIo,
        paired: VoicePair?,
    ): MacUnit {
        val rate: Int = rateFor(handle, request, input)
        val channels: Int = channelsFor(handle, request, input)
        // The voice unit plays on the default output only.
        if (!input && paired != null && handle == api.defaultDevice(input = false)) {
            paired.attached(rate, channels, io)?.let { return it }
        }
        val voice: Set<DesktopVoiceFeature> = if (input) request.voice else emptySet()
        val echo: MacEcho? = if (voice.isEmpty()) null else paired?.echo(rate, channels)
        val spec = MacUnitSpec(
            device = handle,
            input = input,
            sampleRate = rate,
            channelCount = channels,
            voice = voice,
            echoDevice = if (voice.isEmpty()) 0 else api.defaultDevice(input = false),
            echo = echo,
        )
        return api.openUnit(spec, io).also { unit -> echo?.let { paired?.opened(it, unit) } }
    }

    private fun defaultDevice(input: Boolean): MacDevice? =
        api.defaultDevice(input).takeIf { it != 0 }?.let(api::describe)

    private fun rateFor(handle: Int, request: DesktopStreamRequest, input: Boolean): Int =
        if (!input || request.voice.isNotEmpty()) {
            request.format.sampleRate
        } else {
            api.describe(handle)?.nominalRate?.takeIf { it > 0 } ?: request.format.sampleRate
        }

    /**
     * The plain unit takes every channel of the device: asked for fewer, it would hand over the first ones only, and the
     * recorder, which averages many to one, would never hear the others. The voice unit is mono inside.
     */
    private fun channelsFor(handle: Int, request: DesktopStreamRequest, input: Boolean): Int {
        if (!input || request.voice.isNotEmpty()) return request.format.channelCount
        val has: Int = api.describe(handle)?.inputChannels ?: 0
        return if (has > 0) minOf(has, MAX_CAPTURE_CHANNELS) else request.format.channelCount
    }
}

/** Guards an AAC file against use after it was finished. */
private class MacAacWriter(private val file: MacAacFile, private val channelCount: Int) : DesktopAacWriter {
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
        if (status != 0) throw DesktopAudioException(DesktopAudioError.FAILED, platformCode = status.toLong())
    }
}
