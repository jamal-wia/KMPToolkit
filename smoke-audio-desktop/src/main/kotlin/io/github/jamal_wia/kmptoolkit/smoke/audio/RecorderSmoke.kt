package io.github.jamal_wia.kmptoolkit.smoke.audio

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

private val RECORD_FOR = 2.seconds

private const val RIFF_HEADER_BYTES: Int = 12
private const val CHUNK_HEADER_BYTES: Int = 8

/** Sample frames of a WAV image as its `fmt ` and `data` chunks say, or `null` when it is not a whole WAV. */
internal fun wavFrames(image: ByteArray): Long? {
    if (image.size < RIFF_HEADER_BYTES || String(image, 0, 4) != "RIFF" || String(image, 8, 4) != "WAVE") return null
    val bytes: ByteBuffer = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
    var blockAlign = 0
    var at: Int = RIFF_HEADER_BYTES
    while (at + CHUNK_HEADER_BYTES <= image.size) {
        val id = String(image, at, 4)
        val size: Long = bytes.getInt(at + 4).toLong() and 0xFFFF_FFFFL
        val body: Int = at + CHUNK_HEADER_BYTES
        if (size > image.size - body) return null
        if (id == "fmt " && size >= 14) blockAlign = bytes.getShort(body + 12).toInt()
        if (id == "data") return if (blockAlign > 0) size / blockAlign else null
        // Chunks are word aligned.
        at = body + size.toInt() + (size.toInt() and 1)
    }
    return null
}

/** CRC of [bytes] from [from] to [to], most significant bit first, start value 0: the checksums of a FLAC frame. */
internal fun crc(bytes: ByteArray, from: Int, to: Int, polynomial: Int, bits: Int, start: Int = 0): Int {
    var value: Int = start
    for (i: Int in from until to) {
        value = value xor ((bytes[i].toInt() and 0xFF) shl (bits - 8))
        repeat(8) {
            value = if (value and (1 shl (bits - 1)) != 0) (value shl 1) xor polynomial else value shl 1
        }
        value = value and ((1 shl bits) - 1)
    }
    return value
}

/** A frame header: how many sample frames follow, its frame or sample number, and where its payload starts. */
private class FlacHeader(val blockSize: Int, val number: Long, val variable: Boolean, val end: Int)

/** The header of a FLAC frame at [at], `null` when the bytes there are not one (its CRC-8 included). */
private fun flacHeader(image: ByteArray, at: Int): FlacHeader? {
    fun byte(i: Int): Int = if (i < image.size) image[i].toInt() and 0xFF else -1
    if (byte(at) != 0xFF || byte(at + 1) and 0xFE != 0xF8 || byte(at + 3) < 0) return null
    val blockCode: Int = byte(at + 2) shr 4
    val rateCode: Int = byte(at + 2) and 0x0F
    var i: Int = at + 4
    // The number is coded like UTF-8, up to 36 bits.
    val lead: Int = byte(i++)
    if (lead < 0) return null
    val length: Int = Integer.numberOfLeadingZeros(lead.inv() shl 24)
    if (length == 1 || length > 7) return null
    var number: Long = (lead and (0xFF shr (length + 1))).toLong()
    repeat((length - 1).coerceAtLeast(0)) { number = number shl 6 or (byte(i++) and 0x3F).toLong() }
    val blockSize: Int = when (blockCode) {
        0 -> return null
        1 -> 192
        in 2..5 -> 576 shl (blockCode - 2)
        6 -> byte(i++) + 1
        7 -> (byte(i) shl 8 or byte(i + 1)).also { i += 2 } + 1
        else -> 256 shl (blockCode - 8)
    }
    i += when (rateCode) {
        12 -> 1
        13, 14 -> 2
        15 -> return null
        else -> 0
    }
    if (i >= image.size || crc(image, at, i, 0x07, 8) != byte(i)) return null
    return FlacHeader(blockSize, number, byte(at + 1) and 1 == 1, i + 1)
}

/**
 * The sample frames the audio frames of a FLAC image really hold, or `null` when the image is not whole: every frame
 * must have a sound header, follow the one before and match its CRC-16 up to where the next one starts. The total
 * STREAMINFO declares is not believed.
 */
internal fun flacFrames(image: ByteArray): Long? {
    if (image.size < 4 || String(image, 0, 4) != "fLaC") return null
    var at = 4
    do {
        if (at + 4 > image.size) return null
        val last: Boolean = image[at].toInt() and 0x80 != 0
        var length = 0
        for (i: Int in 1..3) length = length shl 8 or (image[at + i].toInt() and 0xFF)
        at += 4 + length
    } while (!last)

    var total = 0L
    var header: FlacHeader? = flacHeader(image, at) ?: return null
    while (header != null) {
        val expected: Long = header.number + if (header.variable) header.blockSize.toLong() else 1L
        var next: FlacHeader? = null
        var sum = 0
        var summed: Int = at
        var end: Int = header.end + 2
        while (true) {
            if (end > image.size) return null
            sum = crc(image, summed, end - 2, 0x8005, 16, sum)
            summed = end - 2
            val stored: Int = (image[end - 2].toInt() and 0xFF) shl 8 or (image[end - 1].toInt() and 0xFF)
            if (sum == stored) {
                if (end == image.size) break
                next = flacHeader(image, end)?.takeIf { it.number == expected }
                if (next != null) break
            }
            end++
        }
        total += header.blockSize
        at = end
        header = next
    }
    return total
}

/**
 * The samples a player plays from an Ogg Opus file, at 48 kHz: the last page's position less the pre-skip; null when
 * [image] is not a complete stream.
 */
internal fun opusFrames(image: ByteArray): Long? {
    var at = 0
    var preSkip: Long? = null
    var granule = 0L
    var ended = false
    while (at + 27 <= image.size && String(image, at, 4, Charsets.US_ASCII) == "OggS") {
        val segments: Int = image[at + 26].toInt() and 0xFF
        if (at + 27 + segments > image.size) return null
        val body: Int = (0 until segments).sumOf { image[at + 27 + it].toInt() and 0xFF }
        val end: Int = at + 27 + segments + body
        if (end > image.size) return null
        // The first page holds OpusHead alone; the pre-skip is its bytes 10..11.
        if (preSkip == null) {
            if (body < 19) return null
            preSkip = littleEndian(image, at + 27 + segments + 10, 2)
        }
        granule = littleEndian(image, at + 6, 8)
        ended = image[at + 5].toInt() and 4 != 0
        at = end
    }
    val skip: Long = preSkip ?: return null
    return if (ended && at == image.size) granule - skip else null
}

private fun littleEndian(bytes: ByteArray, at: Int, size: Int): Long {
    var value = 0L
    for (index in size - 1 downTo 0) value = (value shl 8) or (bytes[at + index].toLong() and 0xFF)
    return value
}

/**
 * Whether the recording's WAV and FLAC, and its Opus file when there is one, hold the same, non-zero number of frames
 * as the result says. [opus] is judged for a recording at 48 kHz, the default.
 */
internal fun judgeRecording(recordedFrames: Long, wav: ByteArray, flac: ByteArray, opus: ByteArray? = null): EngineOutcome {
    val inWav: Long? = wavFrames(wav)
    val inFlac: Long? = flacFrames(flac)
    val inOpus: Long? = if (opus == null) recordedFrames else opusFrames(opus)
    return if (recordedFrames > 0 && inWav == recordedFrames && inFlac == recordedFrames && inOpus == recordedFrames) {
        EngineOutcome.Passed
    } else {
        EngineOutcome.Failed("frames differ: recorded=$recordedFrames wav=$inWav flac=$inFlac opus=$inOpus")
    }
}

/** No microphone here, or no right to it, is a skip; every other refusal is a failure of the library. */
private fun refused(step: String, error: RecorderError): EngineOutcome = when (error) {
    is RecorderError.PermissionDenied, is RecorderError.InputUnavailable -> EngineOutcome.Unavailable
    else -> EngineOutcome.Failed("$step: $error")
}

/**
 * Records two seconds of the default input into a WAV, a FLAC and an Opus file in [directory] and compares their
 * lengths. [recorder] has the Opus add-on.
 */
internal suspend fun recordToFiles(recorder: AudioRecorder, directory: File): EngineOutcome {
    val wav = File(directory, "recording.wav")
    val flac = File(directory, "recording.flac")
    val opus = File(directory, "recording.opus")
    val request = RecordingRequest(
        outputs = RecordingOutputs(
            files = listOf(
                WavOutput(path = wav.absolutePath),
                EncodedOutput(OutputId("flac"), Codec.Flac(), path = flac.absolutePath),
                EncodedOutput(OutputId("opus"), Codec.Opus(), path = opus.absolutePath),
            ),
        ),
    )
    val prepared = recorder.prepare(request)
    if (prepared is RecorderResult.Failure) return refused("prepare", prepared.error)
    val started = recorder.start()
    if (started is RecorderResult.Failure) return refused("start", started.error)
    // Recorded time, not wall time: it moves only when the input delivers.
    val ended: RecorderState = combine(recorder.state, recorder.elapsed) { state, elapsed -> state to elapsed }
        .first { (state, elapsed) ->
            elapsed >= RECORD_FOR || state is RecorderState.Failed || state is RecorderState.Interrupted
        }
        .first
    if (ended is RecorderState.Failed) return refused("recording", ended.error)
    if (ended is RecorderState.Interrupted) return EngineOutcome.Failed("interrupted: ${ended.reason}")
    return when (val stopped: RecorderResult<RecordingResult> = recorder.stop()) {
        is RecorderResult.Failure -> refused("stop", stopped.error)
        is RecorderResult.Success -> judgeRecording(stopped.value.frames, wav.readBytes(), flac.readBytes(), opus.readBytes())
    }
}
