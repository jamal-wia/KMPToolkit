@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.AudioToolbox.AudioConverterGetProperty
import platform.AudioToolbox.AudioConverterGetPropertyInfo
import platform.AudioToolbox.AudioConverterRef
import platform.AudioToolbox.AudioConverterRefVar
import platform.AudioToolbox.AudioConverterSetProperty
import platform.AudioToolbox.ExtAudioFileCreateWithURL
import platform.AudioToolbox.ExtAudioFileDispose
import platform.AudioToolbox.ExtAudioFileGetProperty
import platform.AudioToolbox.ExtAudioFileRef
import platform.AudioToolbox.ExtAudioFileRefVar
import platform.AudioToolbox.ExtAudioFileSetProperty
import platform.AudioToolbox.ExtAudioFileWrite
import platform.AudioToolbox.kAudioConverterApplicableEncodeBitRates
import platform.AudioToolbox.kAudioConverterEncodeBitRate
import platform.AudioToolbox.kAudioFileFlags_EraseFile
import platform.AudioToolbox.kAudioFileM4AType
import platform.AudioToolbox.kExtAudioFileProperty_AudioConverter
import platform.AudioToolbox.kExtAudioFileProperty_ClientDataFormat
import platform.AudioToolbox.kExtAudioFileProperty_ConverterConfig
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.AudioValueRange
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFURLRef
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUnlessOpen
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSURL

private const val AAC: String = "aac"
private const val AAC_FRAMES_PER_PACKET: UInt = 1024u
private const val FLOAT_BYTES: Int = 4

private val AAC_SAMPLE_RATES: Set<Int> = setOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)

/** The protection class of a file; the Simulator accepts one but does not report it back. */
internal interface IosFileProtection {
    fun protectionOf(path: String): String?

    /** `false` when the class could not be set. */
    fun protect(path: String, protection: String?): Boolean
}

private object PlatformFileProtection : IosFileProtection {
    override fun protectionOf(path: String): String? =
        NSFileManager.defaultManager.attributesOfItemAtPath(path, null)?.get(NSFileProtectionKey) as String?

    override fun protect(path: String, protection: String?): Boolean = NSFileManager.defaultManager.setAttributes(
        mapOf<Any?, Any?>(NSFileProtectionKey to protection),
        ofItemAtPath = path,
        error = null,
    )
}

internal object IosAacEncoders : IosAacEncoderPort(PlatformFileProtection)

/** The encoders iOS itself has. */
internal object IosSystemEncoders : EncoderPort {
    private fun of(codec: Codec): EncoderPort = if (codec is Codec.Opus) IosOpusEncoders else IosAacEncoders

    override fun support(codec: Codec, format: PcmFormat): Support = of(codec).support(codec, format)

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> =
        of(codec).open(codec, format, target)
}

private fun <T> failure(status: Int?): EncoderResult<T> =
    EncoderResult.Failure(OutputError.Encoder(AAC, status))

/**
 * The system's AAC encoder, writing M4A through `ExtAudioFile`. The container needs a file, so only
 * [EncoderTarget.Path] is taken. The codec's bit rate is per channel; a total the encoder does not offer for the format
 * becomes the nearest one it does. The file is created with `CompleteUnlessOpen` protection before anything is written.
 */
internal open class IosAacEncoderPort(private val files: IosFileProtection) : EncoderPort {

    override fun support(codec: Codec, format: PcmFormat): Support = when {
        codec !is Codec.Aac -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        format.sampleRate !in AAC_SAMPLE_RATES || format.channelCount > 2 ->
            Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        else -> Support.Supported
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        if (codec !is Codec.Aac || target !is EncoderTarget.Path || support(codec, format) != Support.Supported) {
            return failure(null)
        }
        // The class is set before the system opens the file, so no byte of it is written unprotected or stays
        // unwritable after the screen locks.
        val protected: Boolean = NSFileManager.defaultManager.createFileAtPath(
            target.path,
            contents = null,
            attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUnlessOpen),
        )
        if (!protected) return failure(null)
        return memScoped {
            val output: AudioStreamBasicDescription = alloc<AudioStreamBasicDescription>().apply {
                mSampleRate = format.sampleRate.toDouble()
                mFormatID = kAudioFormatMPEG4AAC
                mFormatFlags = 0u
                mBytesPerPacket = 0u
                mFramesPerPacket = AAC_FRAMES_PER_PACKET
                mBytesPerFrame = 0u
                mChannelsPerFrame = format.channelCount.toUInt()
                mBitsPerChannel = 0u
                mReserved = 0u
            }
            val fileRef: ExtAudioFileRefVar = alloc()
            val url = CFBridgingRetain(NSURL.fileURLWithPath(target.path))
            val created: Int = try {
                val cfUrl: CFURLRef? = url?.reinterpret()
                ExtAudioFileCreateWithURL(
                    cfUrl,
                    kAudioFileM4AType,
                    output.ptr,
                    null,
                    kAudioFileFlags_EraseFile,
                    fileRef.ptr,
                )
            } finally {
                url?.let { CFRelease(it) }
            }
            val file: ExtAudioFileRef? = fileRef.value
            if (created != 0 || file == null) {
                NSFileManager.defaultManager.removeItemAtPath(target.path, null)
                return@memScoped failure(created)
            }
            if (!protect(target.path)) {
                ExtAudioFileDispose(file)
                NSFileManager.defaultManager.removeItemAtPath(target.path, null)
                return@memScoped failure(null)
            }
            val bitRate: UIntVar = alloc<UIntVar>().apply { value = (codec.bitRate * format.channelCount).toUInt() }
            val configured: Int = configure(file, format, bitRate)
            if (configured != 0) {
                ExtAudioFileDispose(file)
                NSFileManager.defaultManager.removeItemAtPath(target.path, null)
                return@memScoped failure(configured)
            }
            EncoderResult.Success(M4aEncoder(file, target.path, format.channelCount, bitRate.value.toInt()))
        }
    }

    // EraseFile may have re-created the file under the default class, so it is read again once the file is open.
    private fun protect(path: String): Boolean =
        files.protectionOf(path) == NSFileProtectionCompleteUnlessOpen ||
            files.protect(path, NSFileProtectionCompleteUnlessOpen)

    /** [bitRate] holds the total asked for and receives the one set. */
    private fun MemScope.configure(file: ExtAudioFileRef, format: PcmFormat, bitRate: UIntVar): Int {
        val client: AudioStreamBasicDescription = alloc<AudioStreamBasicDescription>().apply {
            mSampleRate = format.sampleRate.toDouble()
            mFormatID = kAudioFormatLinearPCM
            mFormatFlags = kAudioFormatFlagIsFloat or kAudioFormatFlagIsPacked
            mBytesPerPacket = (FLOAT_BYTES * format.channelCount).toUInt()
            mFramesPerPacket = 1u
            mBytesPerFrame = (FLOAT_BYTES * format.channelCount).toUInt()
            mChannelsPerFrame = format.channelCount.toUInt()
            mBitsPerChannel = (FLOAT_BYTES * 8).toUInt()
            mReserved = 0u
        }
        val status: Int = ExtAudioFileSetProperty(
            file,
            kExtAudioFileProperty_ClientDataFormat,
            sizeOf<AudioStreamBasicDescription>().convert(),
            client.ptr,
        )
        if (status != 0) return status
        val converterRef: AudioConverterRefVar = alloc()
        val size: UIntVar = alloc<UIntVar>().apply { value = sizeOf<AudioConverterRefVar>().convert() }
        val found: Int =
            ExtAudioFileGetProperty(file, kExtAudioFileProperty_AudioConverter, size.ptr, converterRef.ptr)
        val converter: AudioConverterRef = converterRef.value ?: return found
        bitRate.value = nearestBitRate(converter, bitRate.value.toInt())
        val set: Int = AudioConverterSetProperty(
            converter,
            kAudioConverterEncodeBitRate,
            sizeOf<UIntVar>().convert(),
            bitRate.ptr,
        )
        if (set != 0) return set
        // Makes the file pick the changed converter settings up.
        val config: CPointerVar<kotlinx.cinterop.ByteVar> = alloc()
        config.value = null
        return ExtAudioFileSetProperty(
            file,
            kExtAudioFileProperty_ConverterConfig,
            sizeOf<CPointerVar<kotlinx.cinterop.ByteVar>>().convert(),
            config.ptr,
        )
    }

    private fun MemScope.nearestBitRate(converter: AudioConverterRef, requested: Int): UInt {
        val size: UIntVar = alloc()
        AudioConverterGetPropertyInfo(converter, kAudioConverterApplicableEncodeBitRates, size.ptr, null)
        val count: Int = size.value.toInt() / sizeOf<AudioValueRange>().toInt()
        if (count <= 0) return requested.toUInt()
        val ranges = allocArray<AudioValueRange>(count)
        AudioConverterGetProperty(converter, kAudioConverterApplicableEncodeBitRates, size.ptr, ranges)
        return (0 until count)
            .map { requested.toDouble().coerceIn(ranges[it].mMinimum, ranges[it].mMaximum) }
            .minBy { kotlin.math.abs(it - requested) }
            .toUInt()
    }

    /** One open M4A file. Used from one thread at a time. */
    internal class M4aEncoder(
        private var file: ExtAudioFileRef?,
        private val path: String,
        private val channelCount: Int,
        /** Total bits per second the encoder runs at. */
        val bitRate: Int,
    ) : AudioEncoder {

        override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> {
            val target: ExtAudioFileRef = file ?: return failure(null)
            if (frames <= 0) return EncoderResult.Success(Unit)
            val status: Int = memScoped {
                samples.usePinned { pinned ->
                    val list: AudioBufferList = alloc()
                    list.mNumberBuffers = 1u
                    list.mBuffers[0].mNumberChannels = channelCount.toUInt()
                    list.mBuffers[0].mDataByteSize = (frames * channelCount * FLOAT_BYTES).toUInt()
                    list.mBuffers[0].mData = pinned.addressOf(offset)
                    ExtAudioFileWrite(target, frames.toUInt(), list.ptr)
                }
            }
            return if (status == 0) EncoderResult.Success(Unit) else failure(status)
        }

        override fun finish(): EncoderResult<Unit> {
            val target: ExtAudioFileRef = file ?: return failure(null)
            file = null
            val status: Int = ExtAudioFileDispose(target)
            return if (status == 0) EncoderResult.Success(Unit) else failure(status)
        }

        override fun abandon() {
            val target: ExtAudioFileRef = file ?: return
            file = null
            ExtAudioFileDispose(target)
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }
}
