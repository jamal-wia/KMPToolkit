@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.test.assertIs

internal const val FILE: String = "/opus/take.opus"
internal const val MAX_BYTES: Long = 16L * 1024 * 1024

internal fun pcm(rate: Int, channels: Int): PcmFormat = PcmFormat(rate, channels, SampleFormat.INT16)

internal fun writer(files: FakeFileAccess, path: String = FILE): FileWriter {
    files.createDirectory("/opus")
    return assertIs<FileResult.Success<FileWriter>>(files.createWriter(path)).value
}

internal fun open(writer: FileWriter, format: PcmFormat, codec: Codec.Opus = Codec.Opus()): AudioEncoder =
    assertIs<EncoderResult.Success<AudioEncoder>>(
        ConcentusEncoderPort.open(codec, format, EncoderTarget.Writer(writer)),
    ).value

/** The whole file of [samples] encoded in blocks of [block] frames. */
internal fun encode(
    samples: FloatArray,
    format: PcmFormat,
    codec: Codec.Opus = Codec.Opus(),
    block: Int = 1000,
): ByteArray {
    val files = FakeFileAccess()
    val writer: FileWriter = writer(files)
    val encoder: AudioEncoder = open(writer, format, codec)
    val frames: Int = samples.size / format.channelCount
    var done = 0
    while (done < frames) {
        val step: Int = minOf(block, frames - done)
        assertIs<EncoderResult.Success<Unit>>(encoder.encode(samples, done * format.channelCount, step))
        done += step
    }
    assertIs<EncoderResult.Success<Unit>>(encoder.finish())
    writer.close()
    return read(files)
}

internal fun read(files: FakeFileAccess, path: String = FILE): ByteArray =
    assertIs<FileResult.Success<ByteArray>>(files.readBytes(path, MAX_BYTES)).value
