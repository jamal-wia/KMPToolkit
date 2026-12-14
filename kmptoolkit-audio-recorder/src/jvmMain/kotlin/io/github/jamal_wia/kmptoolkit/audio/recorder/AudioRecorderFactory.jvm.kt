package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Creates an [AudioRecorder] for a desktop JVM.
 *
 * **There is no desktop capture yet:** every [AudioRecorder.prepare] fails with a typed error and nothing is opened
 * or written. [backend] is not consulted yet.
 *
 * @since 8.0.0
 */
@Suppress("UNUSED_PARAMETER")
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    backend: DesktopAudioBackend = DesktopAudioBackend.Auto,
): AudioRecorder = DefaultAudioRecorder(
    engine = JavaSoundUnavailableEngine,
    fileSystem = UnavailableRecordingFileSystem,
    config = AudioRecorderConfig(),
    workerContext = coroutineContext,
    epochClock = EpochClock { System.currentTimeMillis() },
)

/**
 * Creates the [AudioInputs] of a desktop JVM.
 *
 * **There is no desktop capture yet:** no device is listed and every question is answered as unsupported.
 * [backend] is not consulted yet.
 *
 * @since 8.0.0
 */
@Suppress("UNUSED_PARAMETER")
public fun createAudioInputs(backend: DesktopAudioBackend = DesktopAudioBackend.Auto): AudioInputs =
    UnavailableAudioInputs()

@OptIn(ToolkitInheritanceApi::class)
private class UnavailableAudioInputs : AudioInputs {
    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow(emptyList<AudioDeviceInfo>()).asStateFlow()

    override suspend fun support(request: RecordingRequest): SupportReport {
        val no: Support = Support.No(Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME))
        return SupportReport(
            format = no,
            sources = no,
            processing = ProcessingFeature.entries.associateWith { no },
            codecs = request.outputs.files.filterIsInstance<EncodedOutput>().associate { it.id to no },
            input = no,
            monitoring = no,
            pauseKeepInput = no,
            silenceReporting = no,
            captureTimestamps = no,
        )
    }

    override fun showSystemMicrophoneModePicker(): Support =
        Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))

    override fun release(): Unit = Unit
}

/** Stands in until the desktop engine exists: it supports no format, so prepare never reaches the platform. */
private object JavaSoundUnavailableEngine : RecorderEngine {
    override fun hasRecordAudioPermission(): Boolean = true
    override fun supportsFormat(format: AudioFormat): Boolean = false
    override suspend fun prepare(outputPath: String, config: AudioRecorderConfig, maxFileSizeBytes: Long?): Unit =
        error("no desktop capture")

    override fun setEventListener(listener: ((EngineEvent) -> Unit)?): Unit = Unit
    override fun start(): Unit = error("no desktop capture")
    override fun pause(): Unit = error("no desktop capture")
    override fun resume(): Unit = error("no desktop capture")
    override fun peakDbfs(): Float? = null
    override fun stop(): Unit = error("no desktop capture")
    override fun release(): Unit = Unit
}

/** Stands in with the engine above: nothing is writable, so nothing is ever created. */
private object UnavailableRecordingFileSystem : RecordingFileSystem {
    override fun appPrivateDirectory(): String = System.getProperty("user.dir").orEmpty()
    override fun applicationIdentifier(): String = "recordings"
    override fun resolve(directory: String, name: String): String = java.io.File(directory, name).path
    override fun parentOf(path: String): String? = java.io.File(path).parent
    override fun isAbsolute(path: String): Boolean = java.io.File(path).isAbsolute
    override fun ensureWritableDirectory(path: String): Boolean = false
    override fun freeSpaceBytes(path: String): Long = -1L
    override fun exists(path: String): Boolean = false
    override fun delete(path: String): Unit = Unit
}
