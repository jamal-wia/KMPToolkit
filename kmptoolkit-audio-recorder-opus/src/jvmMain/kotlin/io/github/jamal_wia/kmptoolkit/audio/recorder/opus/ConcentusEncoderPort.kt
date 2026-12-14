@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OpusApplication
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggOpusStream
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusHead
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import org.concentus.OpusEncoder
import org.concentus.OpusException
import org.concentus.OpusApplication as ConcentusApplication

private const val OPUS: String = "opus"
private const val VENDOR: String = "kmptoolkit (Concentus)"

/** Opus always decodes at this rate, and Ogg counts its positions in it. */
private const val OPUS_RATE: Int = 48_000

/** Packets per second of 20 ms packets. */
private const val PACKETS_PER_SECOND: Int = 50

/** 20 ms at 48 kHz. */
private const val PACKET_UNITS: Long = (OPUS_RATE / PACKETS_PER_SECOND).toLong()

/** Packets encoded at complexity 0 after the encoder failed at the requested one: one second. */
private const val FALLBACK_PACKETS: Int = PACKETS_PER_SECOND

/** Room for any packet, as libopus recommends. */
private const val MAX_PACKET_BYTES: Int = 4000

private val OPUS_SAMPLE_RATES: Set<Int> = setOf(8000, 12000, 16000, 24000, 48000)

private fun <T> failure(): EncoderResult<T> = EncoderResult.Failure(OutputError.Encoder(OPUS, platformCode = null))

/** The Concentus encoder over the recorder's Ogg writer. */
internal object ConcentusEncoderPort : EncoderPort {

    override fun support(codec: Codec, format: PcmFormat): Support = when {
        codec !is Codec.Opus -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        format.sampleRate !in OPUS_SAMPLE_RATES || format.channelCount > 2 ->
            Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        else -> Support.Supported
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        if (codec !is Codec.Opus || target !is EncoderTarget.Writer || support(codec, format) != Support.Supported) {
            return failure()
        }
        return try {
            val encoder: OpusEncoder = configured(codec, format)
            // Samples at 48 kHz that the encoder's delay puts before the first input sample.
            val preSkip: Int = encoder.lookahead * (OPUS_RATE / format.sampleRate)
            val stream: OggOpusStream = OggOpusStream.open(
                target.writer,
                opusHead(format.channelCount, preSkip, format.sampleRate),
                VENDOR,
            ) ?: return failure()
            EncoderResult.Success(ConcentusEncoder(codec, encoder, stream, format, preSkip))
        } catch (@Suppress("SwallowedException") refused: OpusException) {
            failure()
        }
    }

    /** A Concentus encoder with every setting of [codec]. */
    fun configured(codec: Codec.Opus, format: PcmFormat): OpusEncoder {
        val application: ConcentusApplication = when (codec.application) {
            OpusApplication.VOIP -> ConcentusApplication.OPUS_APPLICATION_VOIP
            OpusApplication.AUDIO -> ConcentusApplication.OPUS_APPLICATION_AUDIO
            OpusApplication.LOW_DELAY -> ConcentusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY
        }
        val encoder = OpusEncoder(format.sampleRate, format.channelCount, application)
        encoder.bitrate = codec.bitRate
        encoder.complexity = codec.complexity
        return encoder
    }
}

/** One open Ogg Opus stream of 20 ms packets. One owner; not thread-safe. */
internal class ConcentusEncoder(
    private val codec: Codec.Opus,
    private var encoder: OpusEncoder,
    private val stream: OggOpusStream,
    private val format: PcmFormat,
    private val preSkip: Int,
) : AudioEncoder {
    /** Input frames per packet, and per channel. */
    private val packetFrames: Int = format.sampleRate / PACKETS_PER_SECOND
    private val pending: ShortArray = ShortArray(packetFrames * format.channelCount)
    private val packet: ByteArray = ByteArray(MAX_PACKET_BYTES)
    private var pendingSamples: Int = 0
    private var inputFrames: Long = 0
    private var packets: Long = 0

    /** Packets left at complexity 0; 0 when [encoder] has the requested settings. */
    private var fallbackLeft: Int = 0
    private var closed: Boolean = false
    private var failed: Boolean = false

    override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> {
        if (closed || failed) return failure()
        if (frames <= 0) return EncoderResult.Success(Unit)
        inputFrames += frames
        val end: Int = offset + frames * format.channelCount
        for (index in offset until end) {
            pending[pendingSamples++] = toPcm(samples[index])
            if (pendingSamples == pending.size && !emit(Long.MAX_VALUE)) return failure()
        }
        return EncoderResult.Success(Unit)
    }

    override fun finish(): EncoderResult<Unit> {
        if (failed) return failure()
        if (closed) return EncoderResult.Success(Unit)
        closed = true
        // The delay holds the end of the audio back: silence pushes it out, and the last granule position says where
        // the audio stops, so that a player drops the rest (RFC 7845 § 4).
        val end: Long = preSkip + inputFrames * (OPUS_RATE / format.sampleRate)
        while (packets * PACKET_UNITS < end) {
            pending.fill(0, pendingSamples)
            pendingSamples = pending.size
            if (!emit(end)) return failure()
        }
        if (!stream.finish()) {
            failed = true
            return failure()
        }
        return EncoderResult.Success(Unit)
    }

    override fun abandon() {
        closed = true
    }

    /** Encodes the full [pending] packet; false when it cannot be encoded or written. [end] caps its position. */
    private fun emit(end: Long): Boolean {
        pendingSamples = 0
        val size: Int = encodePending()
        if (size >= 0) {
            packets++
            if (stream.write(packet.copyOf(size), minOf(packets * PACKET_UNITS, end))) return true
        }
        failed = true
        return false
    }

    /**
     * The size of the packet made of [pending], or -1. Concentus 1.0.0 fails on some loud, clipped input above
     * complexity 0 (an arithmetic assertion that libopus compiles out), leaving the encoder in an unknown state: a new
     * one at complexity 0, which does not take that path, encodes this packet and the following second.
     */
    private fun encodePending(): Int {
        if (fallbackLeft > 0 && --fallbackLeft == 0) replaceEncoder(codec.complexity)
        val size: Int = tryEncode()
        if (size >= 0) return size
        replaceEncoder(0)
        fallbackLeft = FALLBACK_PACKETS
        return tryEncode()
    }

    private fun replaceEncoder(complexity: Int) {
        // The settings were accepted when the file was opened.
        encoder = ConcentusEncoderPort.configured(Codec.Opus(codec.bitRate, codec.application, complexity), format)
    }

    private fun tryEncode(): Int = try {
        encoder.encode(pending, 0, packetFrames, packet, 0, packet.size)
    } catch (@Suppress("SwallowedException") error: OpusException) {
        -1
    } catch (@Suppress("SwallowedException") error: AssertionError) {
        // Concentus reports its internal assertions this way, with or without -ea.
        -1
    } catch (@Suppress("SwallowedException") error: RuntimeException) {
        -1
    }

    private fun toPcm(sample: Float): Short {
        // Not a number becomes silence.
        val scaled: Float = (sample * 32768f).coerceIn(-32768f, 32767f)
        return if (scaled.isNaN()) 0 else kotlin.math.floor(scaled + 0.5f).toInt().toShort()
    }
}
