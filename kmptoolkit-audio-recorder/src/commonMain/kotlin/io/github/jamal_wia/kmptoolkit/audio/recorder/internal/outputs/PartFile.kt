@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavError
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.openWavWriter
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileProtection
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions

/** One open file of an output. One owner. */
internal interface PartFile {
    /** Frames handed over successfully. */
    val frames: Long

    fun write(samples: FloatArray, offset: Int, frames: Int): OutputError?

    /** Keeps what was written and closes; called once. */
    fun close(): OutputError?

    /** The size on disk where it cannot be derived from the frames, else `null`. */
    fun sizeBytes(): Long?
}

internal sealed interface PartOpening {
    class Opened(val part: PartFile) : PartOpening

    /** Nothing is left behind. */
    class Refused(val error: OutputError) : PartOpening
}

/**
 * Creates the files of recordings. A recording has to go on after the screen locks, hence the iOS protection class
 * `CompleteUnlessOpen` (ignored elsewhere).
 */
internal class PartFiles(
    private val files: FileAccess,
    private val encoders: EncoderPort,
    private val maxWavDataBytes: Long?,
) {
    private val options: WriteOptions = WriteOptions(protection = FileProtection.CompleteUnlessOpen)

    fun open(output: FileOutput, format: PcmFormat, path: String): PartOpening = when (output) {
        is WavOutput -> openWav(format, path, output.durability)
        is EncodedOutput -> openEncoded(output, format, path)
        else -> PartOpening.Refused(OutputError.Encoder(output.id.value, platformCode = null))
    }

    fun delete(path: String) {
        files.delete(path)
    }

    private fun openWav(format: PcmFormat, path: String, durability: Durability): PartOpening {
        val opened: WavResult<WavWriter> = if (maxWavDataBytes == null) {
            openWavWriter(files, path, format, options)
        } else {
            openWavWriter(files, path, format, options, maxWavDataBytes)
        }
        return when (opened) {
            is WavResult.Success -> PartOpening.Opened(WavPart(opened.value, durability))
            is WavResult.Failure -> PartOpening.Refused(outputError(opened.error, path))
        }
    }

    private fun openEncoded(output: EncodedOutput, format: PcmFormat, path: String): PartOpening {
        // AAC is written by the platform muxers, which own their file.
        if (output.codec is Codec.Aac) return openEncoder(output.codec, format, path, writer = null)
        val created: FileResult<Unit> = files.writeAtomically(path, ByteArray(0), options)
        if (created is FileResult.Failure) return PartOpening.Refused(OutputError.File(created.error))
        return when (val writer = files.openWriter(path, expectedSize = 0)) {
            is FileResult.Failure -> {
                files.delete(path)
                PartOpening.Refused(OutputError.File(writer.error))
            }

            is FileResult.Success -> openEncoder(output.codec, format, path, writer.value)
        }
    }

    private fun openEncoder(codec: Codec, format: PcmFormat, path: String, writer: FileWriter?): PartOpening {
        val target: EncoderTarget =
            if (writer == null) EncoderTarget.Path(path) else EncoderTarget.Writer(writer)
        return when (val opened: EncoderResult<AudioEncoder> = encoders.open(codec, format, target)) {
            is EncoderResult.Success ->
                PartOpening.Opened(EncodedPart(opened.value, writer, path, format.channelCount))

            is EncoderResult.Failure -> {
                writer?.close()
                files.delete(path)
                PartOpening.Refused(opened.error)
            }
        }
    }

    private fun outputError(error: WavError, path: String): OutputError =
        OutputError.File((error as? WavError.File)?.error ?: FileError.Io(path))

    private inner class WavPart(private val writer: WavWriter, private val durability: Durability) : PartFile {
        override val frames: Long get() = writer.frames

        override fun write(samples: FloatArray, offset: Int, frames: Int): OutputError? {
            val channels: Int = writer.format.channelCount
            val result: WavResult<Unit> = writer.write(samples, offset, frames * channels)
            return (result as? WavResult.Failure)?.let { outputError(it.error, writer.path) }
        }

        override fun close(): OutputError? =
            (writer.finish(durability) as? WavResult.Failure)?.let { outputError(it.error, writer.path) }

        override fun sizeBytes(): Long? = null
    }

    private inner class EncodedPart(
        private val encoder: AudioEncoder,
        private val writer: FileWriter?,
        private val path: String,
        private val channelCount: Int,
    ) : PartFile {
        override var frames: Long = 0L
            private set

        override fun write(samples: FloatArray, offset: Int, frames: Int): OutputError? {
            val result: EncoderResult<Unit> = encoder.encode(samples, offset, frames)
            if (result is EncoderResult.Failure) return result.error
            this.frames += frames
            return null
        }

        override fun close(): OutputError? {
            var error: OutputError? = (encoder.finish() as? EncoderResult.Failure)?.error
            if (writer != null) {
                val synced: FileResult<Unit> = writer.sync(Durability.Synced)
                val closed: FileResult<Unit> = writer.close()
                val failed: FileResult.Failure? = synced as? FileResult.Failure ?: closed as? FileResult.Failure
                if (error == null && failed != null) error = OutputError.File(failed.error)
            }
            return error
        }

        override fun sizeBytes(): Long? = writer?.size ?: files.metadata(path)?.sizeBytes
    }
}
