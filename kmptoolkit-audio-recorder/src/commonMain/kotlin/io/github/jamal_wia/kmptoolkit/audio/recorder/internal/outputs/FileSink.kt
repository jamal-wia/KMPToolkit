package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlannedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.SplitPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat

/**
 * What one file output of a recording has to write.
 *
 * @param trackCount 2 for separate tracks, then one file per track.
 * @param directory where generated names go; the recorder has already checked it.
 * @param baseName `<prefix>_<epochMillis>_<token>`, shared by every output of the recording; unused with an
 *   explicit [FileOutput.path].
 */
internal class FileSinkSpec(
    val output: FileOutput,
    val format: PcmFormat,
    val trackCount: Int,
    val split: SplitPolicy?,
    val directory: String,
    val baseName: String,
)

/** What a sink reports on its own, from any thread. */
internal interface FileSinkListener {
    /** The output can no longer be written; reported at most once. */
    fun onFailed(error: OutputError)

    fun onPartCompleted(file: RecordedFile)
}

internal sealed interface FileSinkOpening {
    class Opened(val sink: FileSink) : FileSinkOpening

    /** Nothing is left behind. */
    class Refused(val error: RecorderError) : FileSinkOpening
}

/** Opens file outputs. The recorder deletes the files itself (cancel, failed prepare), through [FileSink.files]. */
internal fun interface FileSinkFactory {
    suspend fun open(spec: FileSinkSpec, listener: FileSinkListener): FileSinkOpening
}

/** One open file output. Called from the pipeline coroutine only, apart from [files]. */
internal interface FileSink {
    /** Every file created so far, parts included. */
    val files: List<PlannedFile>

    /**
     * Queues quantised audio of [track]; [samples] is not changed afterwards by anyone. Never blocks, never
     * throws: a failure goes to the listener.
     */
    fun write(track: Int, samples: FloatArray)

    /** [frames] of [track] were lost: the file has to hold silence there, so that positions keep matching. */
    fun writeSilence(track: Int, frames: Long)

    /** Writes what is queued, closes the files and returns them. Called once. Never throws. */
    suspend fun finish(): List<RecordedFile>
}
