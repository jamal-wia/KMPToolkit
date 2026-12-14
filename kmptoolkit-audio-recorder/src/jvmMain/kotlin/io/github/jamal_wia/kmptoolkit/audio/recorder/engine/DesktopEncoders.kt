@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAacWriter
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime

private const val AAC: String = "aac"

private val MAC_AAC_RATES: Set<Int> = setOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
private val WINDOWS_AAC_RATES: Set<Int> = setOf(44100, 48000)

/**
 * The AAC encoder of the operating system behind a native desktop host, writing M4A. The codec's bit rate is per
 * channel. There is none on Java Sound or on Linux.
 */
internal class DesktopEncoderPort(private val host: DesktopAudioHost?) : EncoderPort {

    override fun support(codec: Codec, format: PcmFormat): Support {
        if (codec !is Codec.Aac) return no(UnsupportedCode.PLATFORM_CANNOT)
        val rates: Set<Int> = when (host?.runtime) {
            DesktopAudioRuntime.NATIVE_MACOS -> MAC_AAC_RATES
            DesktopAudioRuntime.NATIVE_WINDOWS -> WINDOWS_AAC_RATES
            DesktopAudioRuntime.NATIVE_LINUX -> return no(UnsupportedCode.PLATFORM_CANNOT)
            DesktopAudioRuntime.JAVA_SOUND_ONLY, null -> return no(UnsupportedCode.UNSUPPORTED_RUNTIME)
        }
        // An edition of Windows without the media features has no encoder.
        if (!host.aacAvailable()) return no(UnsupportedCode.PLATFORM_CANNOT)
        return if (format.sampleRate in rates && format.channelCount <= 2) {
            Support.Supported
        } else {
            no(UnsupportedCode.COMBINATION_NOT_OFFERED)
        }
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        if (codec !is Codec.Aac || target !is EncoderTarget.Path || host == null) return failure(null)
        return try {
            val writer: DesktopAacWriter = host.createAacWriter(
                target.path,
                format.sampleRate,
                format.channelCount,
                codec.bitRate * format.channelCount,
            )
            EncoderResult.Success(AacEncoder(writer))
        } catch (error: DesktopAudioException) {
            failure(error)
        }
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    private class AacEncoder(private val writer: DesktopAacWriter) : AudioEncoder {
        override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> = try {
            writer.write(samples, offset, frames)
            EncoderResult.Success(Unit)
        } catch (error: DesktopAudioException) {
            failure(error)
        }

        override fun finish(): EncoderResult<Unit> = try {
            writer.finish()
            EncoderResult.Success(Unit)
        } catch (error: DesktopAudioException) {
            failure(error)
        }

        // The platform has no other way to let go of the file; whoever abandons deletes it.
        override fun abandon() {
            finish()
        }
    }
}

private fun failure(error: DesktopAudioException?): EncoderResult.Failure =
    EncoderResult.Failure(OutputError.Encoder(AAC, error?.platformCode?.toInt()))
