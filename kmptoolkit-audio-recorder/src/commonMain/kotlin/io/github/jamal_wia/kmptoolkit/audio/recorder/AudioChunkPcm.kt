package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec

/**
 * The samples as little-endian 16-bit PCM, interleaved, rounded exactly as a 16-bit WAV file rounds them: with
 * [SampleFormat.INT16] these are the bytes of the recording's WAV.
 *
 * @since 8.0.0
 */
public fun AudioChunk.toPcm16LittleEndian(): ByteArray {
    val bytes = ByteArray(samples.size * 2)
    WavCodec.encodePcm16(samples, destination = bytes)
    return bytes
}

/**
 * [toPcm16LittleEndian] as 16-bit integers, interleaved.
 *
 * @since 8.0.0
 */
public fun AudioChunk.toShortArray(): ShortArray {
    val bytes: ByteArray = toPcm16LittleEndian()
    return ShortArray(samples.size) { index ->
        ((bytes[index * 2].toInt() and 0xFF) or (bytes[index * 2 + 1].toInt() shl 8)).toShort()
    }
}
