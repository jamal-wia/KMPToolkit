package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.DesktopCaptureEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.DesktopEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AddOnEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.DesktopMonitor
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.DefaultFileSinkFactory
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.desktopAudioHost
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates an [AudioRecorder] for a desktop JVM, capturing the microphone through the operating system.
 *
 * On JDK 21 (Java Sound) only the microphone exists: processing, device audio and a choice of input by kind are
 * answered as unsupported. The native hosts of JDK 22+ add device audio and the choice by kind (macOS, Windows, Linux)
 * and processing (macOS, Windows). WAV and FLAC files are written on every runtime, AAC through the operating system's
 * encoder behind the native host of macOS or Windows. Opus is written only when `OpusEncoding` of the
 * `kmptoolkit-audio-recorder-opus` artifact is passed in [encoders]; without it desktop answers
 * [io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode.OPTIONAL_MODULE_MISSING].
 *
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @param backend [DesktopAudioBackend.NATIVE] answers everything as unsupported when the native host cannot be used.
 * @param applicationName what a Linux sound server shows the app as and remembers its volume and device under; `null`
 *   for the program name (the launcher of a `jpackage` application, else the jar or main class). Setting it is
 *   recommended: a main class such as `MainKt` is shared by many applications. The other systems name the app
 *   themselves.
 * @param encoders additional codecs from optional artifacts; for one codec the first that supports it encodes.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    backend: DesktopAudioBackend = DesktopAudioBackend.AUTO,
    coroutineContext: CoroutineContext = Dispatchers.Default,
    applicationName: String? = null,
    encoders: List<DesktopEncoder> = emptyList(),
): AudioRecorder = createDesktopRecorder(
    host = desktopHost(backend),
    fileSystem = DesktopRecordingFileSystem(),
    coroutineContext = coroutineContext,
    applicationName = applicationName,
    addOns = encoders,
)

/**
 * Creates the [AudioInputs] of a desktop JVM. The device list is read while somebody collects it.
 *
 * @param encoders the add-ons the recorder is created with, so that codec support is answered the same way.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioInputs(
    backend: DesktopAudioBackend = DesktopAudioBackend.AUTO,
    encoders: List<DesktopEncoder> = emptyList(),
): AudioInputs = DefaultAudioInputs(DesktopPorts(desktopHost(backend), addOns = encoders).engine)

/** The host behind [backend], or `null` when the one asked for cannot be had. */
@OptIn(ToolkitInternalApi::class)
internal fun desktopHost(
    backend: DesktopAudioBackend,
    host: (preferNative: Boolean) -> DesktopAudioHost = ::desktopAudioHost,
): DesktopAudioHost? = when (backend) {
    DesktopAudioBackend.AUTO -> host(true)
    DesktopAudioBackend.JAVA_SOUND -> host(false)
    DesktopAudioBackend.NATIVE -> host(true).takeIf { it.runtime != DesktopAudioRuntime.JAVA_SOUND_ONLY }
}

/** The platform ports of one recorder. */
@OptIn(ToolkitInternalApi::class)
internal class DesktopPorts(
    host: DesktopAudioHost?,
    applicationName: String? = null,
    addOns: List<DesktopEncoder> = emptyList(),
) {
    val encoders: EncoderPort =
        CommonEncoderPort(AddOnEncoderPort(addOns.map { it.port }, DesktopEncoderPort(host)))
    val monitor: MonitorPort =
        if (host == null) UnavailableMonitorPort else DesktopMonitor(host, applicationName)
    val engine: AudioInputEngine =
        if (host == null) {
            UnavailableAudioInputEngine()
        } else {
            DesktopCaptureEngine(host, encoders, monitor, applicationName = applicationName)
        }
}

@OptIn(ToolkitInternalApi::class)
internal fun createDesktopRecorder(
    host: DesktopAudioHost?,
    fileSystem: RecordingFileSystem,
    coroutineContext: CoroutineContext,
    files: FileAccess = createFileAccess(),
    applicationName: String? = null,
    addOns: List<DesktopEncoder> = emptyList(),
): DefaultAudioRecorder {
    val ports = DesktopPorts(host, applicationName, addOns)
    return DefaultAudioRecorder(
        captureClock = System::nanoTime,
        engine = ports.engine,
        encoders = ports.encoders,
        monitor = ports.monitor,
        fileSinks = DefaultFileSinkFactory(files, ports.encoders, fileSystem, coroutineContext),
        fileSystem = fileSystem,
        workerContext = coroutineContext,
        epochClock = EpochClock { System.currentTimeMillis() },
        requestPermission = host?.let { asked -> { asked.requestPermission() } },
    )
}
