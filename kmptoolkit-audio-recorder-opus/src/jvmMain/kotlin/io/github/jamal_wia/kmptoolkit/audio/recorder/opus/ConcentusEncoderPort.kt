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
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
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

/** Packets encoded at complexity 0 after the first failure of the encoder in a file: one second. */
private const val FALLBACK_PACKETS: Int = PACKETS_PER_SECOND

/** Room for any packet, as libopus recommends. */
private const val MAX_PACKET_BYTES: Int = 4000

private val OPUS_SAMPLE_RATES: Set<Int> = setOf(8000, 12000, 16000, 24000, 48000)

private fun <T> failure(): EncoderResult<T> = EncoderResult.Failure(OutputError.Encoder(OPUS, platformCode = null))

/** One call of Concentus: the size of the packet written to [packet]. Replaced in tests. */
internal fun interface PacketEncoder {
    fun encode(encoder: OpusEncoder, pcm: ShortArray, frames: Int, packet: ByteArray): Int

    companion object {
        val Concentus: PacketEncoder = PacketEncoder { encoder, pcm, frames, packet ->
            encoder.encode(pcm, 0, frames, packet, 0, packet.size)
        }
    }
}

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
        return open(codec, format, target.writer, PacketEncoder.Concentus)
    }

    /** [open] for a format that is supported, encoding through [packetEncoder]. */
    fun open(
        codec: Codec.Opus,
        format: PcmFormat,
        writer: FileWriter,
        packetEncoder: PacketEncoder,
    ): EncoderResult<ConcentusEncoder> {
        return try {
            val encoder: OpusEncoder = configured(codec, format)
            // Samples at 48 kHz that the encoder's delay puts before the first input sample.
            val preSkip: Int = encoder.lookahead * (OPUS_RATE / format.sampleRate)
            val opened: FileResult<OggOpusStream> = OggOpusStream.open(
                writer,
                opusHead(format.channelCount, preSkip, format.sampleRate),
                VENDOR,
            )
            when (opened) {
                is FileResult.Success -> EncoderResult.Success(
                    ConcentusEncoder(codec, encoder, opened.value, format, preSkip, packetEncoder),
                )
                is FileResult.Failure -> EncoderResult.Failure(OutputError.File(opened.error))
            }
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
    private val packetEncoder: PacketEncoder,
) : AudioEncoder {
    /** Input frames per packet, and per channel. */
    private val packetFrames: Int = format.sampleRate / PACKETS_PER_SECOND
    private val pending: ShortArray = ShortArray(packetFrames * format.channelCount)
    private val packet: ByteArray = ByteArray(MAX_PACKET_BYTES)
    private var pendingSamples: Int = 0
    private var inputFrames: Long = 0
    private var packets: Long = 0

    /** Packets left until the requested complexity returns; 0 when no return is pending. */
    private var fallbackLeft: Int = 0
    private var closed: Boolean = false

    /** Concentus gave no packet: nothing more is encoded, the file is still ended properly. */
    private var encoderFailed: Boolean = false

    /** Why the file could not be written; nothing more can be. */
    private var writeError: FileError? = null

    private var encoderFailures: Int = 0

    /** The complexity of the encoder in use; lower than asked for after a failure. */
    val complexity: Int get() = encoder.complexity

    override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> {
        if (closed || broken()) return refusal()
        if (frames <= 0) return EncoderResult.Success(Unit)
        inputFrames += frames
        val end: Int = offset + frames * format.channelCount
        for (index in offset until end) {
            pending[pendingSamples++] = toPcm(samples[index])
            if (pendingSamples == pending.size && !emit(Long.MAX_VALUE)) return refusal()
        }
        return EncoderResult.Success(Unit)
    }

    override fun finish(): EncoderResult<Unit> {
        if (closed) return if (broken()) refusal() else EncoderResult.Success(Unit)
        closed = true
        // The delay holds the end of the audio back: silence pushes it out, and the last granule position says where
        // the audio stops, so that a player drops the rest (RFC 7845 § 4).
        val end: Long = preSkip + inputFrames * (OPUS_RATE / format.sampleRate)
        while (!broken() && packets * PACKET_UNITS < end) {
            pending.fill(0, pendingSamples)
            pendingSamples = pending.size
            emit(end)
        }
        // After a failure of the encoder alone, the packets it did give still get their end of stream.
        if (writeError == null) remember(stream.finish())
        return if (broken()) refusal() else EncoderResult.Success(Unit)
    }

    override fun abandon() {
        closed = true
    }

    private fun broken(): Boolean = encoderFailed || writeError != null

    /** The answer of a call that cannot be served: the encoder's own failure counts before that of the file. */
    private fun refusal(): EncoderResult<Unit> {
        val unwritten: FileError? = writeError
        return if (encoderFailed || unwritten == null) failure() else EncoderResult.Failure(OutputError.File(unwritten))
    }

    private fun remember(result: FileResult<Unit>) {
        if (result is FileResult.Failure) writeError = result.error
    }

    /** Encodes the full [pending] packet; false when it cannot be encoded or written. [end] caps its position. */
    private fun emit(end: Long): Boolean {
        pendingSamples = 0
        val size: Int = encodePending()
        if (size < 0) {
            encoderFailed = true
            return false
        }
        packets++
        remember(stream.write(packet.copyOf(size), minOf(packets * PACKET_UNITS, end)))
        return writeError == null
    }

    /**
     * The size of the packet made of [pending], or -1. Concentus 1.0.0 fails on some loud, clipped input above
     * complexity 0 (an arithmetic assertion that libopus compiles out), leaving the encoder in an unknown state: a new
     * one at complexity 0, which does not take that path, encodes this packet. The first time the requested complexity
     * returns after a second; input that fails again would keep failing, so then complexity 0 stays for the file.
     * Every new encoder starts without the few milliseconds its predecessor still held, so switches are kept rare.
     */
    private fun encodePending(): Int {
        if (fallbackLeft > 0 && --fallbackLeft == 0) replaceEncoder(codec.complexity)
        val size: Int = tryEncode()
        if (size >= 0) return size
        replaceEncoder(0)
        fallbackLeft = if (++encoderFailures == 1) FALLBACK_PACKETS else 0
        return tryEncode()
    }

    private fun replaceEncoder(complexity: Int) {
        // The settings were accepted when the file was opened.
        encoder = ConcentusEncoderPort.configured(Codec.Opus(codec.bitRate, codec.application, complexity), format)
    }

    private fun tryEncode(): Int = try {
        packetEncoder.encode(encoder, pending, packetFrames, packet)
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
