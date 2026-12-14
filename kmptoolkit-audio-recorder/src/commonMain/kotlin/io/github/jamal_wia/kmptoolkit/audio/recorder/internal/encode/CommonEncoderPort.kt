@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.FlacEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * The encoders of a platform plus FLAC, which this module brings itself on every platform. Everything else is asked
 * of [platform]; without one it is unsupported.
 */
internal class CommonEncoderPort(private val platform: EncoderPort? = null) : EncoderPort {
    override fun support(codec: Codec, format: PcmFormat): Support = when (codec) {
        is Codec.Flac -> Support.Supported
        else -> platform?.support(codec, format) ?: Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        val refused: EncoderResult<AudioEncoder> =
            EncoderResult.Failure(OutputError.Encoder(codec.toString(), platformCode = null))
        if (codec !is Codec.Flac) return platform?.open(codec, format, target) ?: refused
        return when (target) {
            is EncoderTarget.Writer -> FlacEncoder.open(target.writer, format, codec.compressionLevel)
            is EncoderTarget.Path -> refused
        }
    }
}
