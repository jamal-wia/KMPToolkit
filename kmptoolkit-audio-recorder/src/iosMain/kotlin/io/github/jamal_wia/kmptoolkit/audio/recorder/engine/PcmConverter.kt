@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.convertChannels
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioChannelLayout
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.CoreAudioTypes.kAudioChannelLayoutTag_DiscreteInOrder

/** Extra output frames for the converter's own buffering. */
private const val HEADROOM_FRAMES: Int = 64

/**
 * Converts tap buffers of [from] into interleaved Float32 at [sampleRate], with the channels of [from]: the system's
 * converter would keep the first channels and drop the rest, so channel counts are converted by the library. Keeps
 * the resampler's state between calls, so it is used for one stream and from one thread.
 */
internal class PcmConverter(
    private val from: AVAudioFormat,
    private val sampleRate: Int,
) {
    val channelCount: Int = from.channelCount.toInt()

    // Above two channels a format is described by a layout only.
    private val to: AVAudioFormat = if (channelCount <= 2) {
        AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = sampleRate.toDouble(),
            channels = from.channelCount,
            interleaved = false,
        )
    } else {
        AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = sampleRate.toDouble(),
            interleaved = false,
            channelLayout = from.channelLayout ?: discreteLayout(channelCount),
        )
    }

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

/** [channels] channels in order with no meaning attached: what an input without a layout of its own has. */
internal fun discreteLayout(channels: Int): AVAudioChannelLayout =
    AVAudioChannelLayout(layoutTag = kAudioChannelLayoutTag_DiscreteInOrder or channels.toUInt())

/**
 * A [PcmConverter] over interleaved Float32 frames of one source format with one or two channels, delivering
 * [channelCount] channels, converted as everywhere else in the library.
 */
internal class InterleavedConverter(
    val sourceSampleRate: Int,
    val sourceChannelCount: Int,
    sampleRate: Int,
    private val channelCount: Int,
) {
    private val from: AVAudioFormat = AVAudioFormat(
        commonFormat = AVAudioPCMFormatFloat32,
        sampleRate = sourceSampleRate.toDouble(),
        channels = sourceChannelCount.toUInt(),
        interleaved = false,
    )

    private val converter: PcmConverter = PcmConverter(from, sampleRate)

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
        val converted: FloatArray = converter.convert(buffer)
        if (sourceChannelCount == channelCount) return converted
        return convertChannels(converted, 0, converted.size / sourceChannelCount, sourceChannelCount, channelCount)
    }
}
