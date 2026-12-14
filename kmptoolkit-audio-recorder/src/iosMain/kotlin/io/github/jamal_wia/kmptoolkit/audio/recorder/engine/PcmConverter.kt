@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32

/** Extra output frames for the converter's own buffering. */
private const val HEADROOM_FRAMES: Int = 64

/**
 * Converts tap buffers of [from] into interleaved Float32 at [sampleRate] and [channelCount]. Keeps the resampler's
 * state between calls, so it is used for one stream and from one thread.
 */
internal class PcmConverter(
    private val from: AVAudioFormat,
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    private val to: AVAudioFormat = AVAudioFormat(
        commonFormat = AVAudioPCMFormatFloat32,
        sampleRate = sampleRate.toDouble(),
        channels = channelCount.toUInt(),
        interleaved = false,
    )

    private val converter: AVAudioConverter = AVAudioConverter(fromFormat = from, toFormat = to)

    /** The converted samples, empty while the converter is still filling its own buffer. */
    fun convert(input: AVAudioPCMBuffer): FloatArray {
        val frames: Int = input.frameLength.toInt()
        if (frames == 0) return FloatArray(0)
        val capacity: Int = (frames * sampleRate / from.sampleRate).toInt() + HEADROOM_FRAMES
        val output = AVAudioPCMBuffer(pCMFormat = to, frameCapacity = capacity.toUInt())
        var supplied = false
        val status = converter.convertToBuffer(output, error = null) { _, state ->
            if (supplied) {
                state!!.pointed.value = AVAudioConverterInputStatus_NoDataNow
                null
            } else {
                supplied = true
                state!!.pointed.value = AVAudioConverterInputStatus_HaveData
                input
            }
        }
        check(status != AVAudioConverterOutputStatus_Error) { "The audio converter failed." }
        return interleave(output)
    }

    private fun interleave(buffer: AVAudioPCMBuffer): FloatArray {
        val frames: Int = buffer.frameLength.toInt()
        val channels = buffer.floatChannelData ?: return FloatArray(0)
        val samples = FloatArray(frames * channelCount)
        for (channel in 0 until channelCount) {
            val data: kotlinx.cinterop.CPointer<FloatVar> = channels[channel] ?: continue
            for (frame in 0 until frames) samples[frame * channelCount + channel] = data[frame]
        }
        return samples
    }
}

/** A [PcmConverter] over interleaved Float32 frames of one source format, with one or two channels. */
internal class InterleavedConverter(
    val sourceSampleRate: Int,
    val sourceChannelCount: Int,
    sampleRate: Int,
    channelCount: Int,
) {
    private val from: AVAudioFormat = AVAudioFormat(
        commonFormat = AVAudioPCMFormatFloat32,
        sampleRate = sourceSampleRate.toDouble(),
        channels = sourceChannelCount.toUInt(),
        interleaved = false,
    )

    private val converter: PcmConverter = PcmConverter(from, sampleRate, channelCount)

    fun convert(samples: FloatArray): FloatArray {
        val frames: Int = samples.size / sourceChannelCount
        if (frames == 0) return FloatArray(0)
        val buffer = AVAudioPCMBuffer(pCMFormat = from, frameCapacity = frames.toUInt())
        val channels = buffer.floatChannelData ?: return FloatArray(0)
        for (channel in 0 until sourceChannelCount) {
            val data: kotlinx.cinterop.CPointer<FloatVar> = channels[channel] ?: return FloatArray(0)
            for (frame in 0 until frames) data[frame] = samples[frame * sourceChannelCount + channel]
        }
        buffer.frameLength = frames.toUInt()
        return converter.convert(buffer)
    }
}
