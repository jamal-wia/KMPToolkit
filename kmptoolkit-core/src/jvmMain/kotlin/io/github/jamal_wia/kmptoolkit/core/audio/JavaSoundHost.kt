@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val NUMBERED_SUFFIX = Regex(" #\\d+$")

/** A microphone interface may deliver more than 16 bits; playback has nothing to gain from asking. */
private val CAPTURE_INTEGERS: List<DesktopSampleFormat> =
    listOf(DesktopSampleFormat.INT32, DesktopSampleFormat.INT24, DesktopSampleFormat.INT16)
private val RENDER_INTEGERS: List<DesktopSampleFormat> = listOf(DesktopSampleFormat.INT16)

/** The hosts of this process. */
internal object ProcessHosts {
    val javaSound: DesktopAudioHost by lazy {
        JavaSoundHost(SystemLineCatalog, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private val native: NativeChoice = NativeChoice { selectNativeHost(HostEnvironment.system()) { javaSound } }

    val preferNative: DesktopAudioHost get() = native.get()
}

/**
 * [DesktopAudioHost] over `javax.sound.sampled`. Java Sound has no device events, so the device list is read every
 * [pollInterval] on [scope], and only while somebody collects [devices].
 */
internal class JavaSoundHost(
    private val catalog: LineCatalog,
    private val scope: CoroutineScope,
    private val pollInterval: Duration = 2.seconds,
    private val javaHome: String = System.getProperty("java.home").orEmpty(),
) : DesktopAudioHost {

    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.JAVA_SOUND_ONLY

    private val deviceList: MutableStateFlow<List<DesktopDevice>> = MutableStateFlow(readDevices(emptyList()))

    override val devices: StateFlow<List<DesktopDevice>> = deviceList.asStateFlow()

    init {
        scope.launch {
            deviceList.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collectLatest { collected ->
                    while (collected && isActive) {
                        deviceList.value = readDevices(deviceList.value)
                        delay(pollInterval)
                    }
                }
        }
    }

    // A failing look keeps the previous answer: a device list is informative, opening reports the real error.
    private fun readDevices(previous: List<DesktopDevice>): List<DesktopDevice> = try {
        catalog.devices()
    } catch (_: Exception) {
        previous
    }

    // A named device that left the list is gone; the default one can only be watched by what it moves. A failing look
    // tells nothing. A numbered id counts as present while its name is: removing one of two twins renumbers the other.
    private fun watch(deviceId: String?): DesktopStallWatch = DesktopStallWatch(scope, present = present@{
        if (deviceId == null) return@present true
        val names: List<String> = runCatching { catalog.deviceNames() }.getOrNull() ?: return@present true
        deviceId in names || deviceId.replace(NUMBERED_SUFFIX, "") in names
    })

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream {
        // Java Sound reaches the microphone of macOS through CoreAudio, which asks the user as the native host does.
        if (isPackagedWithoutMicrophoneDescription(javaHome)) {
            throw DesktopAudioException(DesktopAudioError.PERMISSION_DENIED)
        }
        val (line: CaptureLine, format: DesktopStreamFormat) = openFirst(request, CAPTURE_INTEGERS) { candidate ->
            catalog.openCapture(request.deviceId, candidate, request.framesPerBuffer)
        }
        return JavaSoundCaptureStream(line, format, request.framesPerBuffer, sink, watch(request.deviceId))
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        val (line: RenderLine, format: DesktopStreamFormat) = openFirst(request, RENDER_INTEGERS) { candidate ->
            catalog.openRender(request.deviceId, candidate, request.framesPerBuffer)
        }
        return JavaSoundRenderStream(line, format, request.framesPerBuffer, source, watch(request.deviceId))
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream = throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)

    /**
     * Float is tried first when it was asked for, then [integers] in turn; the last one, 16-bit, is what every line can
     * be expected to take. A driver refuses a format it cannot do in more than one way, so any failure that is not
     * about the device or the permission moves on.
     */
    private fun <L> openFirst(
        request: DesktopStreamRequest,
        integers: List<DesktopSampleFormat>,
        open: (DesktopStreamFormat) -> L,
    ): Pair<L, DesktopStreamFormat> {
        val wanted: DesktopStreamFormat = request.format
        // A request for 16-bit is taken at its word.
        val tried: List<DesktopSampleFormat> = if (wanted.sampleFormat == DesktopSampleFormat.FLOAT32) {
            listOf(DesktopSampleFormat.FLOAT32) + integers
        } else {
            listOf(DesktopSampleFormat.INT16)
        }
        val candidates: List<DesktopStreamFormat> = tried.map {
            DesktopStreamFormat(wanted.sampleRate, wanted.channelCount, it)
        }
        for (candidate: DesktopStreamFormat in candidates.dropLast(1)) {
            try {
                return open(candidate) to candidate
            } catch (error: DesktopAudioException) {
                if (error.error != DesktopAudioError.UNSUPPORTED_FORMAT && error.error != DesktopAudioError.FAILED) {
                    throw error
                }
            }
        }
        return open(candidates.last()) to candidates.last()
    }
}
