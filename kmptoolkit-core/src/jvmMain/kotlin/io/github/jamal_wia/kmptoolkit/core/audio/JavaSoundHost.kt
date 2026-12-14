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

/** The hosts of this process. */
internal object ProcessHosts {
    val javaSound: DesktopAudioHost by lazy {
        JavaSoundHost(SystemLineCatalog, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    val preferNative: DesktopAudioHost by lazy { selectNativeHost(HostEnvironment.system()) { javaSound } }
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
        val (line: CaptureLine, format: DesktopStreamFormat) = openFirst(request) { candidate ->
            catalog.openCapture(request.deviceId, candidate, request.framesPerBuffer)
        }
        return JavaSoundCaptureStream(line, format, request.framesPerBuffer, sink, watch(request.deviceId))
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        val (line: RenderLine, format: DesktopStreamFormat) = openFirst(request) { candidate ->
            catalog.openRender(request.deviceId, candidate, request.framesPerBuffer)
        }
        return JavaSoundRenderStream(line, format, request.framesPerBuffer, source, watch(request.deviceId))
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream = throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)

    /** Float is tried first when it was asked for; 16-bit is what every line can be expected to take. */
    private fun <L> openFirst(
        request: DesktopStreamRequest,
        open: (DesktopStreamFormat) -> L,
    ): Pair<L, DesktopStreamFormat> {
        val wanted: DesktopStreamFormat = request.format
        if (wanted.sampleFormat == DesktopSampleFormat.FLOAT32) {
            try {
                return open(wanted) to wanted
            } catch (error: DesktopAudioException) {
                if (error.error != DesktopAudioError.UNSUPPORTED_FORMAT) throw error
            }
        }
        val integer = DesktopStreamFormat(wanted.sampleRate, wanted.channelCount, DesktopSampleFormat.INT16)
        return open(integer) to integer
    }
}
