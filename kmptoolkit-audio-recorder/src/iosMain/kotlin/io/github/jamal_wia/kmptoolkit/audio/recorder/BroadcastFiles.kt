@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.FlacEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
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
 * format of a track changes and when a WAV file is full; WAV and FLAC parts are numbered on their own. A file that cannot be written any more keeps what it has and
 * is left alone until the next part. Not thread-safe: the forwarder guards it.
 */
internal class BroadcastFiles(
    private val files: FileAccess,
    private val outputs: BroadcastOutputs,
    private val channelName: String,
    private val startMillis: Long,
    private val directory: () -> String?,
    private val maxWavDataBytes: Long? = null,
) {
    /** Set for good once a file could not be opened, written or closed. */
    var failed: Boolean = false
        private set

    fun wavLimit(format: PcmFormat): Long = maxWavDataBytes ?: WavCodec.maxDataBytes(format)

    private val tracks: MutableMap<BroadcastTrack, Track> = mutableMapOf()

    fun write(track: BroadcastTrack, block: PcmBlock) {
        if (!outputs.wav && !outputs.flac) return
        val format = PcmFormat(block.sampleRate, block.channelCount, SampleFormat.INT16)
        var current: Track? = tracks[track]
        if (current == null || current.format != format) {
            val folder: String = directory() ?: return
            current?.close()
            current = Track(folder, track, format, (current?.wavPart ?: 0) + 1, (current?.flacPart ?: 0) + 1)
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
        var wavPart: Int,
        val flacPart: Int,
    ) {
        private var wav: WavWriter? = if (outputs.wav) openWav() else null
        private var flac: Flac? = if (outputs.flac) openFlac() else null

        fun write(block: PcmBlock) {
            writeWav(block)
            val encoder: Flac = flac ?: return
            if (encoder.encoder.encode(block.samples, 0, block.frames) is EncoderResult.Failure) {
                encoder.writer.close()
                flac = null
                failed = true
            }
        }

        private fun writeWav(block: PcmBlock) {
            val writer: WavWriter = wav ?: return
            val length: Int = block.frames * block.channelCount
            val result: WavResult<Unit> = writer.write(block.samples, 0, length)
            if (result !is WavResult.Failure) return
            wav = null
            if (writer.finish() is WavResult.Failure) failed = true
            // A full file goes on in the next part; anything else ends this output.
            if (result.error is WavError.SizeLimitReached && writer.dataBytes > 0) {
                wavPart++
                wav = openWav()
                writeWav(block)
            } else {
                failed = true
            }
        }

        fun close() {
            if (wav?.finish() is WavResult.Failure) failed = true
            wav = null
            flac?.let {
                val encoded: Boolean = it.encoder.finish() is EncoderResult.Success
                val synced: Boolean = it.writer.sync() is FileResult.Success
                val closed: Boolean = it.writer.close() is FileResult.Success
                if (!encoded || !synced || !closed) failed = true
            }
            flac = null
        }

        private fun openWav(): WavWriter? {
            val path: String = path(folder, track, wavPart, "wav")
            val opened = openWavWriter(files, path, format, OPTIONS, wavLimit(format))
            if (opened is WavResult.Failure) failed = true
            return (opened as? WavResult.Success)?.value
        }

        private fun openFlac(): Flac? {
            val path: String = path(folder, track, flacPart, "flac")
            val writer: FileWriter = when (val created = files.createWriter(path, OPTIONS)) {
                is FileResult.Failure -> {
                    failed = true
                    return null
                }
                is FileResult.Success -> created.value
            }
            return when (val opened = FlacEncoder.open(writer, format, FLAC_LEVEL)) {
                is EncoderResult.Success -> Flac(writer, opened.value)
                is EncoderResult.Failure -> {
                    writer.close()
                    files.delete(path)
                    failed = true
                    null
                }
            }
        }
    }

    private class Flac(val writer: FileWriter, val encoder: FlacEncoder)
}
