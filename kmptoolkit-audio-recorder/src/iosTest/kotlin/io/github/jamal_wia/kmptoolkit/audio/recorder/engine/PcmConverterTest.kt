@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import platform.AVFAudio.AVAudioChannelLayout
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioChannelLayoutTag_Quadraphonic
import platform.CoreAudioTypes.kAudioFormatFlagIsNonInterleaved
import platform.CoreAudioTypes.kAudioFormatFlagsNativeFloatPacked
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

private const val RATE: Int = 48_000
private const val FRAMES: Int = 480

class PcmConverterTest {

    @Test
    fun stereoToMono_isTheAverageOfBothChannels_notTheFirstOne() {
        val stereo = FloatArray(FRAMES * 2) { if (it % 2 == 0) 1f else 0f }

        val mono: FloatArray = InterleavedConverter(RATE, 2, RATE, 1).convert(stereo)

        assertEquals(FRAMES, mono.size)
        assertTrue(mono.all { abs(it - 0.5f) < 1e-4f }, mono.take(8).toString())
    }

    @Test
    fun monoToStereo_copiesTheChannel() {
        val stereo: FloatArray = InterleavedConverter(RATE, 1, RATE, 2).convert(FloatArray(FRAMES) { 0.25f })

        assertEquals(FRAMES * 2, stereo.size)
        assertTrue(stereo.all { abs(it - 0.25f) < 1e-4f }, stereo.take(8).toString())
    }

    @Test
    fun channelsWithADiscreteLayout_areAllDelivered() = memScoped {
        val description: AudioStreamBasicDescription = alloc()
        description.mSampleRate = RATE.toDouble()
        description.mFormatID = kAudioFormatLinearPCM
        description.mFormatFlags = kAudioFormatFlagsNativeFloatPacked or kAudioFormatFlagIsNonInterleaved
        description.mBytesPerPacket = 4u
        description.mFramesPerPacket = 1u
        description.mBytesPerFrame = 4u
        description.mChannelsPerFrame = 4u
        description.mBitsPerChannel = 32u
        // The system makes no multichannel format without a layout, so the converter's replacement for an absent
        // one cannot be reached through it; what is checked is that the replacement converts every channel.
        assertFails { AVAudioFormat(streamDescription = description.ptr) }
        val format = AVAudioFormat(streamDescription = description.ptr, channelLayout = discreteLayout(4))
        val input = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = FRAMES.toUInt())
        for (channel in 0 until 4) {
            val data: kotlinx.cinterop.CPointer<FloatVar> = input.floatChannelData!![channel]!!
            for (frame in 0 until FRAMES) data[frame] = channel / 4f
        }
        input.frameLength = FRAMES.toUInt()

        val samples: FloatArray = PcmConverter(format, RATE).convert(input)

        assertEquals(List(4) { it / 4f }, samples.take(4).toList())
    }

    @Test
    fun moreThanTwoChannels_areAllDelivered() {
        val layout = AVAudioChannelLayout(layoutTag = kAudioChannelLayoutTag_Quadraphonic)
        val format = AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = RATE.toDouble(),
            interleaved = false,
            channelLayout = layout,
        )
        val input = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = FRAMES.toUInt())
        for (channel in 0 until 4) {
            val data: kotlinx.cinterop.CPointer<FloatVar> = input.floatChannelData!![channel]!!
            for (frame in 0 until FRAMES) data[frame] = channel / 4f
        }
        input.frameLength = FRAMES.toUInt()
        val converter = PcmConverter(format, RATE)

        val samples: FloatArray = converter.convert(input)

        assertEquals(4, converter.channelCount)
        assertEquals(List(4) { it / 4f }, samples.take(4).toList())
    }
}
