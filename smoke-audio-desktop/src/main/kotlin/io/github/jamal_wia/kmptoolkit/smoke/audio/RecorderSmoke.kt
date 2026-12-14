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
private const val FLAC_STREAMINFO_END: Int = 42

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

/** The total sample frames the STREAMINFO block of a FLAC image declares, or `null` when there is none. */
internal fun flacFrames(image: ByteArray): Long? {
    if (image.size < FLAC_STREAMINFO_END || String(image, 0, 4) != "fLaC" || image[4].toInt() and 0x7F != 0) return null
    // STREAMINFO starts at byte 8; the 36-bit total is the low 4 bits of its byte 13 and the 4 bytes after.
    var total: Long = (image[21].toInt() and 0x0F).toLong()
    for (i: Int in 22..25) total = total shl 8 or (image[i].toLong() and 0xFF)
    // 0 means the encoder never wrote the total.
    return total.takeIf { it > 0 }
}

/** Whether the recording's WAV and FLAC hold the same, non-zero number of frames as the result says. */
internal fun judgeRecording(recordedFrames: Long, wav: ByteArray, flac: ByteArray): EngineOutcome {
    val inWav: Long? = wavFrames(wav)
    val inFlac: Long? = flacFrames(flac)
    return if (recordedFrames > 0 && inWav == recordedFrames && inFlac == recordedFrames) {
        EngineOutcome.Passed
    } else {
        EngineOutcome.Failed("frames differ: recorded=$recordedFrames wav=$inWav flac=$inFlac")
    }
}

/** No microphone here, or no right to it, is a skip; every other refusal is a failure of the library. */
private fun refused(step: String, error: RecorderError): EngineOutcome = when (error) {
    is RecorderError.PermissionDenied, is RecorderError.InputUnavailable -> EngineOutcome.Unavailable
    else -> EngineOutcome.Failed("$step: $error")
}

/** Records two seconds of the default input into a WAV and a FLAC file in [directory] and compares their lengths. */
internal suspend fun recordToWavAndFlac(recorder: AudioRecorder, directory: File): EngineOutcome {
    val wav = File(directory, "recording.wav")
    val flac = File(directory, "recording.flac")
    val request = RecordingRequest(
        outputs = RecordingOutputs(
            files = listOf(
                WavOutput(path = wav.absolutePath),
                EncodedOutput(OutputId("flac"), Codec.Flac(), path = flac.absolutePath),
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
        is RecorderResult.Success -> judgeRecording(stopped.value.frames, wav.readBytes(), flac.readBytes())
    }
}
