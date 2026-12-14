@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlannedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingFileSystem
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The names of the files of one output. */
internal class PartNames(private val spec: FileSinkSpec, private val fileSystem: RecordingFileSystem) {
    fun path(track: Int, part: Int): String {
        val explicit: String? = spec.output.path
        val trackSuffix: String = if (track == 0) "" else "_t$track"
        val partSuffix = "_p" + part.toString().padStart(2, '0')
        if (explicit == null) {
            val name = "${spec.baseName}_${fileSafe(spec.output.id.value)}$trackSuffix$partSuffix"
            return fileSystem.resolve(spec.directory, "$name.${extension(spec.output)}")
        }
        val suffix: String = if (part == 1) trackSuffix else trackSuffix + partSuffix
        val nameStart: Int = maxOf(explicit.lastIndexOf('/'), explicit.lastIndexOf('\\')) + 1
        val dot: Int = explicit.lastIndexOf('.')
        return if (dot > nameStart) {
            explicit.substring(0, dot) + suffix + explicit.substring(dot)
        } else {
            explicit + suffix
        }
    }

    /** An output id is any text; `~hex` keeps it a single safe name and two ids from sharing one. */
    private fun fileSafe(id: String): String = buildString {
        for (byte in id.encodeToByteArray()) {
            val char: Char = (byte.toInt() and 0xFF).toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '-') {
                append(char)
            } else {
                append('~').append((byte.toInt() and 0xFF).toString(16).padStart(2, '0'))
            }
        }
    }

    private fun extension(output: FileOutput): String = when {
        output is WavOutput -> "wav"
        output is EncodedOutput && output.codec is Codec.Flac -> "flac"
        output is EncodedOutput && output.codec is Codec.Opus -> "opus"
        else -> "m4a"
    }
}

private sealed interface SinkMessage {
    class Audio(val track: Int, val samples: FloatArray) : SinkMessage
    class Silence(val track: Int, val frames: Long) : SinkMessage

    /** Closes the files at this point of the queue. */
    object Close : SinkMessage
}

/** The most frames of silence written in one step. */
private const val SILENCE_STEP: Int = 4096

/**
 * The file sinks of a recording: WAV and encoded files, split into parts, each output written by its own worker so
 * that a slow disk delays nothing else.
 *
 * @param maxWavDataBytes a smaller WAV size limit than the format allows, for tests.
 */
internal class DefaultFileSinkFactory(
    files: FileAccess,
    encoders: EncoderPort,
    private val fileSystem: RecordingFileSystem,
    workerContext: CoroutineContext,
    private val maxWavDataBytes: Long? = null,
) : FileSinkFactory {
    private val parts: PartFiles = PartFiles(files, encoders, maxWavDataBytes)
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + workerContext.minusKey(Job))

    override suspend fun open(spec: FileSinkSpec, listener: FileSinkListener): FileSinkOpening {
        val sink = DefaultFileSink(spec, listener, parts, PartNames(spec, fileSystem), maxWavDataBytes)
        val refused: OutputError? = sink.openFirstParts()
        if (refused != null) {
            return FileSinkOpening.Refused(RecorderError.OutputOpenFailed(spec.output.id, refused))
        }
        sink.start(scope)
        return FileSinkOpening.Opened(sink)
    }
}

private class Track(val number: Int, val split: SplitController) {
    var part: PartFile? = null
    var path: String = ""
    var partNumber: Int = 0

    /** The recording position of the first frame of the current part. */
    var partStart: Long = 0
}

private class DefaultFileSink(
    private val spec: FileSinkSpec,
    private val listener: FileSinkListener,
    private val parts: PartFiles,
    private val names: PartNames,
    maxWavDataBytes: Long?,
) : FileSink {
    private val channelCount: Int = spec.format.channelCount

    /** Frames that may wait for the disk. */
    private val capacity: Long = framesIn(
        when (val output: FileOutput = spec.output) {
            is WavOutput -> output.backlog
            is EncodedOutput -> output.backlog
            else -> error("unknown output")
        },
        spec.format.sampleRate,
    ).coerceAtLeast(1)

    private val tracks: List<Track> = List(spec.trackCount) { number ->
        Track(
            number,
            SplitController.of(
                spec.format,
                spec.split,
                wav = spec.output is WavOutput,
                maxDataBytes = maxWavDataBytes ?: WavCodec.maxDataBytes(spec.format),
            ),
        )
    }
    private val queue: Channel<SinkMessage> = Channel(Channel.UNLIMITED)
    private val queuedFrames: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val refusing: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val failed: MutableStateFlow<OutputError?> = MutableStateFlow(null)
    private val planned: MutableStateFlow<List<PlannedFile>> = MutableStateFlow(emptyList())
    private var worker: Job? = null

    // Confined to the worker, and to finish() once the worker is over.
    private val closedFiles: MutableList<RecordedFile> = mutableListOf()
    private var closed: Boolean = false

    override val files: List<PlannedFile> get() = planned.value

    /** Opens part 1 of every track; on failure removes what was created and returns why. */
    fun openFirstParts(): OutputError? {
        for (track in tracks) {
            val error: OutputError = openNextPart(track) ?: continue
            for (opened in tracks) {
                val part: PartFile = opened.part ?: continue
                part.close()
                parts.delete(opened.path)
            }
            return error
        }
        return null
    }

    fun start(scope: CoroutineScope) {
        worker = scope.launch {
            for (message in queue) handle(message)
            closeAll()
        }
    }

    override fun write(track: Int, samples: FloatArray) {
        if (refusing.value) return
        val frames: Long = (samples.size / channelCount).toLong()
        val waiting: Long = queuedFrames.value
        if (waiting > 0 && waiting + frames > capacity) {
            refusing.value = true
            report(OutputError.Backlog(waiting + frames))
            queue.trySend(SinkMessage.Close)
            return
        }
        queuedFrames.update { it + frames }
        queue.trySend(SinkMessage.Audio(track, samples))
    }

    override fun writeSilence(track: Int, frames: Long) {
        if (!refusing.value && frames > 0) queue.trySend(SinkMessage.Silence(track, frames))
    }

    override suspend fun finish(): List<RecordedFile> {
        refusing.value = true
        queue.close()
        worker?.join()
        // A worker that was never allowed to run leaves its queue behind.
        while (true) handle(queue.tryReceive().getOrNull() ?: break)
        closeAll()
        return closedFiles.sortedWith(compareBy({ it.part }, { it.track }))
    }

    private fun handle(message: SinkMessage) {
        try {
            when (message) {
                is SinkMessage.Audio -> {
                    val frames: Int = message.samples.size / channelCount
                    append(tracks[message.track], message.samples, frames)
                    queuedFrames.update { it - frames }
                }

                is SinkMessage.Silence -> {
                    val silence = FloatArray(minOf(message.frames, SILENCE_STEP.toLong()).toInt() * channelCount)
                    var left: Long = message.frames
                    while (left > 0 && !closed) {
                        val step: Int = minOf(left, SILENCE_STEP.toLong()).toInt()
                        append(tracks[message.track], silence, step)
                        left -= step
                    }
                }

                SinkMessage.Close -> closeAll()
            }
        } catch (exception: Exception) {
            // A platform encoder must not take the recording down with it.
            fail(OutputError.Encoder(exception::class.simpleName.orEmpty(), platformCode = null))
        }
    }

    private fun append(track: Track, samples: FloatArray, frames: Int) {
        var done = 0
        while (done < frames && !closed) {
            val current: PartFile = track.part ?: return
            val room: Long = track.split.room(current.frames)
            if (room == 0L) {
                roll(track)
                continue
            }
            val step: Int = minOf(room, (frames - done).toLong()).toInt()
            val error: OutputError? = current.write(samples, done * channelCount, step)
            if (error != null) {
                fail(error)
                return
            }
            current.sizeBytes()?.let(track.split::written)
            done += step
        }
    }

    private fun roll(track: Track) {
        // A backlog overflow still writes what was queued, so a full part is complete whatever was reported.
        val full: RecordedFile = closePart(track, outputError = null) ?: return
        val error: OutputError? = full.error
        if (error != null) {
            fail(error)
            return
        }
        listener.onPartCompleted(full)
        openNextPart(track)?.let(::fail)
    }

    private fun openNextPart(track: Track): OutputError? {
        val number: Int = track.partNumber + 1
        val path: String = names.path(track.number, number)
        return when (val opening: PartOpening = parts.open(spec.output, spec.format, path)) {
            is PartOpening.Refused -> opening.error
            is PartOpening.Opened -> {
                track.part = opening.part
                track.path = path
                track.partNumber = number
                track.split.newPart()
                planned.update { it + PlannedFile(spec.output.id, path, track.number) }
                null
            }
        }
    }

    private fun closePart(track: Track, outputError: OutputError?): RecordedFile? {
        val part: PartFile = track.part ?: return null
        track.part = null
        val closeError: OutputError? = try {
            part.close()
        } catch (exception: Exception) {
            OutputError.Encoder(exception::class.simpleName.orEmpty(), platformCode = null)
        }
        val error: OutputError? = outputError ?: closeError
        val file = RecordedFile(
            output = spec.output.id,
            path = track.path,
            part = track.partNumber,
            track = track.number,
            startFrame = track.partStart,
            frames = part.frames,
            complete = error == null,
            error = error,
        )
        track.partStart += part.frames
        closedFiles += file
        return file
    }

    private fun fail(error: OutputError) {
        refusing.value = true
        report(error)
        closeAll()
    }

    private fun report(error: OutputError) {
        if (failed.compareAndSet(null, error)) listener.onFailed(error)
    }

    private fun closeAll() {
        if (closed) return
        closed = true
        for (track in tracks) {
            val file: RecordedFile = closePart(track, failed.value) ?: continue
            // A failure that only closing showed has not been reported yet.
            file.error?.let(::report)
        }
    }
}
