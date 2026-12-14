@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.FlacEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavError
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.openWavWriter
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.ExistingFile
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileProtection
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions

/** The extension has little memory and time to spare: a middle level with short predictors. */
private const val FLAC_LEVEL: Int = 3

/** The files stay writable when the screen locks, and can be created while it is locked. */
private val OPTIONS: WriteOptions = WriteOptions(
    existing = ExistingFile.Fail,
    protection = FileProtection.CompleteUnlessOpen,
    createParentDirectories = true,
)

/**
 * The files the extension writes by itself: per track a WAV and/or a FLAC of 16-bit samples, in
 * `<App Group>/<directoryName>/<channelName>-<app|mic>-<startMillis>_p<NN>.<wav|flac>`. A new part starts when the
 * format of a track changes and when a WAV file is full. A file that cannot be written any more keeps what it has and
 * is left alone until the next part. Not thread-safe: the forwarder guards it.
 */
internal class BroadcastFiles(
    private val files: FileAccess,
    private val outputs: BroadcastOutputs,
    private val channelName: String,
    private val startMillis: Long,
    private val directory: () -> String?,
    private val maxWavDataBytes: Long = Long.MAX_VALUE,
) {
    private val tracks: MutableMap<BroadcastTrack, Track> = mutableMapOf()

    fun write(track: BroadcastTrack, block: PcmBlock) {
        if (!outputs.wav && !outputs.flac) return
        val format = PcmFormat(block.sampleRate, block.channelCount, SampleFormat.INT16)
        var current: Track? = tracks[track]
        if (current == null || current.format != format) {
            val folder: String = directory() ?: return
            current?.close()
            val part: Int = (current?.part ?: 0) + 1
            current = Track(folder, track, format, part)
            tracks[track] = current
        }
        current.write(block)
    }

    fun finish() {
        tracks.values.forEach { it.close() }
        tracks.clear()
    }

    private fun path(folder: String, track: BroadcastTrack, part: Int, extension: String): String {
        val name: String = if (track == BroadcastTrack.MICROPHONE) "mic" else "app"
        val number: String = part.toString().padStart(2, '0')
        return "$folder/${outputs.directoryName}/$channelName-$name-${startMillis}_p$number.$extension"
    }

    private inner class Track(
        private val folder: String,
        private val track: BroadcastTrack,
        val format: PcmFormat,
        var part: Int,
    ) {
        private var wav: WavWriter? = if (outputs.wav) openWav() else null
        private var flac: Flac? = if (outputs.flac) openFlac() else null

        fun write(block: PcmBlock) {
            writeWav(block)
            val encoder: Flac = flac ?: return
            if (encoder.encoder.encode(block.samples, 0, block.frames) is EncoderResult.Failure) {
                encoder.writer.close()
                flac = null
            }
        }

        private fun writeWav(block: PcmBlock) {
            val writer: WavWriter = wav ?: return
            val length: Int = block.frames * block.channelCount
            val result: WavResult<Unit> = writer.write(block.samples, 0, length)
            if (result !is WavResult.Failure) return
            writer.finish()
            wav = null
            // A full file goes on in the next part; anything else ends this output.
            if (result.error is WavError.SizeLimitReached && writer.dataBytes > 0) {
                part++
                wav = openWav()
                writeWav(block)
            }
        }

        fun close() {
            wav?.finish()
            wav = null
            flac?.let {
                it.encoder.finish()
                it.writer.sync()
                it.writer.close()
            }
            flac = null
        }

        private fun openWav(): WavWriter? {
            val opened = openWavWriter(files, path(folder, track, part, "wav"), format, OPTIONS, maxWavDataBytes)
            return (opened as? WavResult.Success)?.value
        }

        private fun openFlac(): Flac? {
            val path: String = path(folder, track, part, "flac")
            val writer: FileWriter = when (val created = files.createWriter(path, OPTIONS)) {
                is FileResult.Failure -> return null
                is FileResult.Success -> created.value
            }
            return when (val opened = FlacEncoder.open(writer, format, FLAC_LEVEL)) {
                is EncoderResult.Success -> Flac(writer, opened.value)
                is EncoderResult.Failure -> {
                    writer.close()
                    files.delete(path)
                    null
                }
            }
        }
    }

    private class Flac(val writer: FileWriter, val encoder: FlacEncoder)
}
