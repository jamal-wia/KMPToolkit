@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.DefaultFileSinkFactory
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.Paths
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileKind
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The real recorder over ports given by the caller, writing its files through [files]. For test doubles and for
 * platform assembly; an application uses the platform factory.
 *
 * Recordings without a directory of their own go under `/recordings/app`. Every recorder made here has a microphone
 * of its own: two of them do not exclude each other. File names are numbered and dated by [timeSource], counted from
 * this call.
 *
 * @param encoders the platform codecs; FLAC is built in. `null` offers FLAC only.
 * @param monitor `null`: monitoring is unsupported.
 * @since 8.0.0
 */
@ToolkitInternalApi
public fun createAudioRecorder(
    engine: AudioInputEngine,
    files: FileAccess,
    coroutineContext: CoroutineContext,
    timeSource: TimeSource = TimeSource.Monotonic,
    encoders: EncoderPort? = null,
    monitor: MonitorPort? = null,
): AudioRecorder {
    val common = CommonEncoderPort(encoders)
    val fileSystem: RecordingFileSystem = FileAccessRecordingFileSystem(files)
    val origin: TimeMark = timeSource.markNow()
    var recordings = 0
    return DefaultAudioRecorder(
        engine = engine,
        encoders = common,
        monitor = monitor ?: UnavailableMonitorPort,
        fileSinks = DefaultFileSinkFactory(files, common, fileSystem, coroutineContext),
        fileSystem = fileSystem,
        workerContext = coroutineContext,
        epochClock = EpochClock { origin.elapsedNow().inWholeMilliseconds },
        // Prepares are serialised by the recorder, so a plain counter is enough.
        fileNameToken = FileNameToken { (++recordings).toString() },
        timeSource = timeSource,
        owners = MicrophoneOwners(),
    )
}

/** The recorder's view of a [FileAccess], with `/` paths. */
internal class FileAccessRecordingFileSystem(
    private val files: FileAccess,
    // path-hygiene-ignore: PH4 the default directory of a recorder over an injected file system, not a host path
    private val base: String = "/recordings",
) : RecordingFileSystem {
    override fun appPrivateDirectory(): String = base

    override fun applicationIdentifier(): String = "app"

    // A path that starts with '/' is taken as it is written, which is what an in-memory file system names its
    // entries with; anything else is a path of the host (a drive or a share on Windows) and follows the host's rules.
    override fun resolve(directory: String, name: String): String =
        if (isLogical(directory)) "${directory.trimEnd('/')}/$name" else Paths.join(directory, name)

    override fun parentOf(path: String): String? =
        if (isLogical(path)) path.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
        else Paths.parentOf(path)

    override fun isAbsolute(path: String): Boolean = isLogical(path) || Paths.isAbsolute(path)

    // path-hygiene-ignore: PH5 a logical name of an injected file system starts with '/' on every host
    private fun isLogical(path: String): Boolean = path.startsWith('/')

    override fun ensureWritableDirectory(path: String): Boolean {
        files.createDirectories(path)
        return files.metadata(path)?.kind == FileKind.Directory
    }

    override fun freeSpaceBytes(path: String): Long = files.freeSpaceBytes(path) ?: -1L

    override fun exists(path: String): Boolean = files.metadata(path) != null

    override fun isRegularFile(path: String): Boolean = files.metadata(path)?.kind == FileKind.RegularFile

    override fun delete(path: String) {
        files.delete(path)
    }
}
