@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggOpusStream
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusHead
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioCompressedBuffer
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioConverterOutputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioConverterOutputStatus_HaveData
import platform.AVFAudio.AVAudioConverterPrimeMethod_Normal
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.applicableEncodeBitRates
import platform.AVFAudio.maximumOutputPacketSize
import platform.AVFAudio.setBitRate
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatOpus
import platform.Foundation.NSNumber

private const val OPUS: String = "opus"

/** Opus always decodes at this rate, and Ogg counts its positions in it. */
private const val OPUS_RATE: Int = 48_000

/** 20 ms at 48 kHz. */
private const val FRAMES_PER_PACKET: Int = 960

private const val PACKETS_PER_CALL: UInt = 16u

private val OPUS_SAMPLE_RATES: Set<Int> = setOf(8000, 12000, 16000, 24000, 48000)

private fun <T> failure(): EncoderResult<T> = EncoderResult.Failure(OutputError.Encoder(OPUS, platformCode = null))

/**
 * The system's Opus encoder (`AVAudioConverter`) over the recorder's Ogg writer, so a cut-off file keeps every whole
 * page. It takes the rates Opus itself has, mono or stereo. [Codec.Opus.bitRate] becomes the nearest rate the encoder
 * offers; the system encoder has no setting for the application or the complexity, which are not used.
 */
internal object IosOpusEncoders : EncoderPort {

    override fun support(codec: Codec, format: PcmFormat): Support = when {
        codec !is Codec.Opus -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        format.sampleRate !in OPUS_SAMPLE_RATES || format.channelCount > 2 ->
            Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        converter(format) == null -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        else -> Support.Supported
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        if (codec !is Codec.Opus || target !is EncoderTarget.Writer || support(codec, format) != Support.Supported) {
            return failure()
        }
        val converter: Converter = converter(format) ?: return failure()
        converter.system.setBitRate(nearestBitRate(converter.system, codec.bitRate))
        converter.system.primeMethod = AVAudioConverterPrimeMethod_Normal
        val preSkip: Int = converter.system.primeInfo.useContents { leadingFrames.toInt() }
        val opened: FileResult<OggOpusStream> = OggOpusStream.open(
            target.writer,
            opusHead(format.channelCount, preSkip, format.sampleRate),
        )
        val stream: OggOpusStream = when (opened) {
            is FileResult.Success -> opened.value
            is FileResult.Failure -> return EncoderResult.Failure(OutputError.File(opened.error))
        }
        return EncoderResult.Success(Encoder(converter, stream, format, preSkip))
    }

    private fun converter(format: PcmFormat): Converter? {
        val from = AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = format.sampleRate.toDouble(),
            channels = format.channelCount.toUInt(),
            interleaved = false,
        )
        val to: AVAudioFormat = memScoped {
            val description: AudioStreamBasicDescription = alloc<AudioStreamBasicDescription>().apply {
                mSampleRate = OPUS_RATE.toDouble()
                mFormatID = kAudioFormatOpus
                mFormatFlags = 0u
                mBytesPerPacket = 0u
                mFramesPerPacket = FRAMES_PER_PACKET.toUInt()
                mBytesPerFrame = 0u
                mChannelsPerFrame = format.channelCount.toUInt()
                mBitsPerChannel = 0u
                mReserved = 0u
            }
            AVAudioFormat(streamDescription = description.ptr)
        }
        // The Objective-C initialiser answers nil for a conversion the system does not have, which Kotlin/Native
        // turns into a NullPointerException.
        val system: AVAudioConverter = try {
            AVAudioConverter(fromFormat = from, toFormat = to)
        } catch (@Suppress("SwallowedException") missing: NullPointerException) {
            return null
        }
        return Converter(system, from, to)
    }

    private fun nearestBitRate(converter: AVAudioConverter, requested: Int): Long = converter.applicableEncodeBitRates
        .orEmpty()
        .map { (it as NSNumber).longValue }
        .minByOrNull { kotlin.math.abs(it - requested) }
        ?: requested.toLong()

    internal class Converter(val system: AVAudioConverter, val from: AVAudioFormat, val to: AVAudioFormat)

    /** One open Ogg Opus stream. Used from one thread at a time. */
    internal class Encoder(
        private val converter: Converter,
        private val stream: OggOpusStream,
        private val format: PcmFormat,
        /** Samples at 48 kHz a player drops from the start. */
        val preSkip: Int,
    ) : AudioEncoder {
        private var inputFrames: Long = 0
        private var granule: Long = 0
        private var closed: Boolean = false
        private var failed: Boolean = false

        /** Why the file could not be written, told apart from a failing converter. */
        private var fileError: FileError? = null

        override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> {
            if (closed || failed) return refusal()
            if (frames <= 0) return EncoderResult.Success(Unit)
            val input: AVAudioPCMBuffer = buffer(samples, offset, frames) ?: return fail()
            inputFrames += frames
            return if (drain(input, last = false)) EncoderResult.Success(Unit) else fail()
        }

        override fun finish(): EncoderResult<Unit> {
            if (closed || failed) return refusal()
            closed = true
            // Silence behind the audio pushes its end, which the encoder's delay holds back, into a packet.
            val tail: Int = ((preSkip.toLong() * format.sampleRate + OPUS_RATE - 1) / OPUS_RATE).toInt()
            val silence: AVAudioPCMBuffer? =
                if (tail > 0) buffer(FloatArray(tail * format.channelCount), 0, tail) else null
            val drained: Boolean = drain(silence, last = true)
            val written: Boolean = remember(stream.finish())
            return if (written && drained) EncoderResult.Success(Unit) else refusal()
        }

        override fun abandon() {
            closed = true
        }

        private fun fail(): EncoderResult<Unit> {
            failed = true
            return refusal()
        }

        private fun refusal(): EncoderResult<Unit> =
            fileError?.let { EncoderResult.Failure(OutputError.File(it)) } ?: failure()

        /** False, with the error kept, when [result] is a failed write. */
        private fun remember(result: FileResult<Unit>): Boolean {
            if (result is FileResult.Failure) fileError = result.error
            return result is FileResult.Success
        }

        private fun buffer(samples: FloatArray, offset: Int, frames: Int): AVAudioPCMBuffer? {
            val buffer = AVAudioPCMBuffer(pCMFormat = converter.from, frameCapacity = frames.toUInt())
            val channels = buffer.floatChannelData ?: return null
            for (channel in 0 until format.channelCount) {
                val data: kotlinx.cinterop.CPointer<FloatVar> = channels[channel] ?: return null
                for (frame in 0 until frames) data[frame] = samples[offset + frame * format.channelCount + channel]
            }
            buffer.frameLength = frames.toUInt()
            return buffer
        }

        /** Feeds [input] and writes every packet that comes out; [last] ends the converter's stream. */
        private fun drain(input: AVAudioPCMBuffer?, last: Boolean): Boolean {
            var supplied = false
            while (true) {
                val output = AVAudioCompressedBuffer(
                    format = converter.to,
                    packetCapacity = PACKETS_PER_CALL,
                    maximumPacketSize = converter.system.maximumOutputPacketSize,
                )
                val status = converter.system.convertToBuffer(output, error = null) { _, state ->
                    if (!supplied && input != null) {
                        supplied = true
                        state!!.pointed.value = AVAudioConverterInputStatus_HaveData
                        input
                    } else {
                        state!!.pointed.value =
                            if (last) AVAudioConverterInputStatus_EndOfStream else AVAudioConverterInputStatus_NoDataNow
                        null
                    }
                }
                if (status == AVAudioConverterOutputStatus_Error) return false
                if (!write(output, last)) return false
                if (status == AVAudioConverterOutputStatus_EndOfStream) return true
                if (status != AVAudioConverterOutputStatus_HaveData || output.packetCount == 0u) return true
            }
        }

        private fun write(output: AVAudioCompressedBuffer, last: Boolean): Boolean {
            val count: Int = output.packetCount.toInt()
            if (count == 0) return true
            val descriptions = output.packetDescriptions ?: return false
            val data = output.data?.reinterpret<ByteVar>() ?: return false
            // While ending, the positions stop where the audio does, so that the padding is not played.
            val end: Long = if (last) preSkip + inputFrames * OPUS_RATE / format.sampleRate else Long.MAX_VALUE
            for (index in 0 until count) {
                val description = descriptions[index]
                val packet: ByteArray = kotlinx.cinterop.interpretCPointer<ByteVar>(
                    data.rawValue + description.mStartOffset,
                )!!.readBytes(description.mDataByteSize.toInt())
                val start: Long = granule
                granule += FRAMES_PER_PACKET
                // A packet of padding only is not written: just the last page may stop inside its packets.
                if (start >= end) continue
                if (!remember(stream.write(packet, minOf(granule, end)))) return false
            }
            return true
        }
    }
}
