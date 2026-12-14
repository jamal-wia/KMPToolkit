package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.DesktopCaptureEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.DesktopMonitor
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.desktopAudioHost
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates an [AudioRecorder] for a desktop JVM, capturing the microphone through the operating system.
 *
 * On JDK 21 (Java Sound) only the microphone exists: processing, device audio and a choice of input by kind are
 * answered as unsupported. **No file is written yet:** a request with a file output fails with a typed error.
 *
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @param backend [DesktopAudioBackend.Native] answers everything as unsupported when the native host cannot be used.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    backend: DesktopAudioBackend = DesktopAudioBackend.Auto,
): AudioRecorder = createDesktopRecorder(
    host = desktopHost(backend),
    fileSystem = DesktopRecordingFileSystem(),
    coroutineContext = coroutineContext,
)

/**
 * Creates the [AudioInputs] of a desktop JVM. The device list is read while somebody collects it.
 *
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioInputs(backend: DesktopAudioBackend = DesktopAudioBackend.Auto): AudioInputs =
    DefaultAudioInputs(desktopPorts(desktopHost(backend)).first)

/** The host behind [backend], or `null` when the one asked for cannot be had. */
@OptIn(ToolkitInternalApi::class)
internal fun desktopHost(
    backend: DesktopAudioBackend,
    host: (preferNative: Boolean) -> DesktopAudioHost = ::desktopAudioHost,
): DesktopAudioHost? = when (backend) {
    DesktopAudioBackend.Auto -> host(true)
    DesktopAudioBackend.JavaSound -> host(false)
    DesktopAudioBackend.Native -> host(true).takeIf { it.runtime != DesktopAudioRuntime.JAVA_SOUND_ONLY }
}

@OptIn(ToolkitInternalApi::class)
internal fun desktopPorts(host: DesktopAudioHost?): Pair<AudioInputEngine, MonitorPort> {
    if (host == null) return UnavailableAudioInputEngine() to UnavailableMonitorPort
    val monitor = DesktopMonitor(host)
    return DesktopCaptureEngine(host, UnavailableEncoderPort, monitor) to monitor
}

@OptIn(ToolkitInternalApi::class)
internal fun createDesktopRecorder(
    host: DesktopAudioHost?,
    fileSystem: RecordingFileSystem,
    coroutineContext: CoroutineContext,
): DefaultAudioRecorder {
    val (engine: AudioInputEngine, monitor: MonitorPort) = desktopPorts(host)
    return DefaultAudioRecorder(
        engine = engine,
        encoders = UnavailableEncoderPort,
        monitor = monitor,
        fileSinks = UnavailableFileSinks,
        fileSystem = fileSystem,
        workerContext = coroutineContext,
        epochClock = EpochClock { System.currentTimeMillis() },
    )
}
