package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates an [AudioRecorder] for a desktop JVM.
 *
 * **There is no desktop capture yet:** every [AudioRecorder.prepare] fails with a typed error and nothing is opened
 * or written. [backend] is not consulted yet.
 *
 * @since 8.0.0
 */
@Suppress("UNUSED_PARAMETER")
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    backend: DesktopAudioBackend = DesktopAudioBackend.Auto,
): AudioRecorder = DefaultAudioRecorder(
    engine = UnavailableAudioInputEngine(),
    encoders = UnavailableEncoderPort,
    monitor = UnavailableMonitorPort,
    fileSinks = UnavailableFileSinks,
    fileSystem = UnavailableRecordingFileSystem,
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
@OptIn(ToolkitInternalApi::class)
public fun createAudioInputs(backend: DesktopAudioBackend = DesktopAudioBackend.Auto): AudioInputs =
    DefaultAudioInputs(UnavailableAudioInputEngine())

/** Stands in until the desktop engine exists: nothing is writable, so nothing is ever created. */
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
