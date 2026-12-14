@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import java.io.IOException
import kotlin.math.roundToInt

private const val AAC_MIME: String = "audio/mp4a-latm"
private const val OPUS_MIME: String = "audio/opus"
private const val OPUS_SDK: Int = 29

/** Attempts without any progress after which the codec is taken to be stuck; each real attempt waits a moment. */
private const val STALL_LIMIT: Int = 500

/**
 * How long one attempt waits for output once the input has ended, and after how many empty ones the stream is given
 * up: two seconds together, for a slow or throttled device to finish its last frames.
 */
private const val END_WAIT_US: Long = 10_000
private const val END_STALL_LIMIT: Int = 200

/** What one encoder is asked to produce. */
internal class CodecRequest(
    val mime: String,
    val sampleRate: Int,
    val channelCount: Int,
    val bitRate: Int,
    /** Opus encoder effort, 0..10; null for codecs without it. */
    val complexity: Int? = null,
)

/** What a codec hands out. */
internal sealed interface CodecOutput {
    /** Nothing is ready. */
    data object TryAgain : CodecOutput

    /** The output format is known; it precedes every packet. [codecConfig] is the codec's own header, if any. */
    class FormatChanged(val format: Any, val codecConfig: ByteArray?) : CodecOutput

    class Packet(val bytes: ByteArray, val presentationTimeUs: Long, val endOfStream: Boolean) : CodecOutput
}

/** One running `MediaCodec` encoder. */
internal interface CodecSession {
    /**
     * Queues as much of [pcm] from [offset] as one input buffer takes and returns the number of bytes taken, or -1
     * when no input buffer is free. [endOfStream] is set on an empty last buffer.
     */
    fun queueInput(pcm: ByteArray, offset: Int, length: Int, presentationTimeUs: Long, endOfStream: Boolean): Int

    /** Waits at most [timeoutUs] for output. */
    fun dequeueOutput(timeoutUs: Long): CodecOutput

    fun release()
}

/** One `MediaMuxer` writing an MPEG-4 file. */
internal interface MuxerPort {
    fun start(format: Any)

    fun write(bytes: ByteArray, presentationTimeUs: Long)

    fun stop()

    fun release()
}

internal interface CodecPort {
    val sdk: Int

    /** Whether the device lists an encoder for [request]. */
    fun hasEncoder(request: CodecRequest): Boolean

    fun createEncoder(request: CodecRequest): CodecSession

    fun createMuxer(path: String): MuxerPort
}

/** Where Opus packets go: an Ogg stream over the recorder's crash-safe writer. */
internal interface OpusContainer {
    /**
     * Writes one Opus packet; a failure when the file cannot be written. [endFrames] is the Ogg Opus granule position
     * after this packet (RFC 7845): samples of all packets so far, at 48 kHz whatever the input rate, pre-skip
     * included.
     */
    fun write(packet: ByteArray, endFrames: Long): FileResult<Unit>

    fun finish(): FileResult<Unit>
}

internal fun interface OpusContainerFactory {
    fun open(writer: FileWriter, head: ByteArray): FileResult<OpusContainer>
}

/**
 * AAC in an MPEG-4 file through `MediaCodec` and `MediaMuxer`, and Opus through `MediaCodec` into [opus]. Without an
 * [opus] container Opus is answered as a missing module. FLAC is the recorder's own and not offered here.
 */
internal class AndroidEncoderPort(
    private val codecs: CodecPort,
    private val opus: OpusContainerFactory?,
) : EncoderPort {

    override fun support(codec: Codec, format: PcmFormat): Support = when (codec) {
        is Codec.Aac -> supportedIf(codecs.hasEncoder(codec.request(format)))
        is Codec.Opus -> when {
            codecs.sdk < OPUS_SDK ->
                Support.No(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, OPUS_SDK.toString()))
            opus == null -> Support.No(Unsupported(UnsupportedCode.OPTIONAL_MODULE_MISSING))
            else -> supportedIf(codecs.hasEncoder(codec.request(format)))
        }
        else -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
    }

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> {
        val name: String = codec.toString()
        if (support(codec, format) != Support.Supported) return failure(name)
        return try {
            when {
                codec is Codec.Aac && target is EncoderTarget.Path -> EncoderResult.Success(
                    openEncoder(name, codec.request(format), format, Mp4Sink(codecs.createMuxer(target.path))),
                )
                codec is Codec.Opus && target is EncoderTarget.Writer -> EncoderResult.Success(
                    openEncoder(name, codec.request(format), format, OggSink(target.writer, checkNotNull(opus))),
                )
                else -> failure(name)
            }
        } catch (@Suppress("SwallowedException") refused: IOException) {
            failure(name)
        } catch (@Suppress("SwallowedException") refused: IllegalStateException) {
            failure(name)
        } catch (@Suppress("SwallowedException") refused: IllegalArgumentException) {
            failure(name)
        }
    }

    private fun openEncoder(name: String, request: CodecRequest, format: PcmFormat, sink: PacketSink): AudioEncoder {
        var session: CodecSession? = null
        try {
            session = codecs.createEncoder(request)
        } finally {
            if (session == null) sink.release()
        }
        return MediaCodecEncoder(name, checkNotNull(session), sink, format.sampleRate, format.channelCount)
    }

    private fun Codec.Aac.request(format: PcmFormat): CodecRequest =
        // The codec takes the rate of the whole stream; Codec.Aac states it per channel.
        CodecRequest(AAC_MIME, format.sampleRate, format.channelCount, bitRate * format.channelCount)

    private fun Codec.Opus.request(format: PcmFormat): CodecRequest =
        CodecRequest(OPUS_MIME, format.sampleRate, format.channelCount, bitRate, complexity)

    private fun supportedIf(present: Boolean): Support =
        if (present) Support.Supported else Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))

    private fun <T> failure(codec: String): EncoderResult<T> =
        EncoderResult.Failure(OutputError.Encoder(codec, platformCode = null))
}

/** Where the packets of a codec end up. */
private interface PacketSink {
    fun format(format: Any, codecConfig: ByteArray?)

    fun packet(bytes: ByteArray, presentationTimeUs: Long)

    fun finish()

    fun release()
}

private class Mp4Sink(private val muxer: MuxerPort) : PacketSink {
    private var started: Boolean = false

    override fun format(format: Any, codecConfig: ByteArray?) {
        muxer.start(format)
        started = true
    }

    override fun packet(bytes: ByteArray, presentationTimeUs: Long) {
        check(started) { "packet before the output format" }
        muxer.write(bytes, presentationTimeUs)
    }

    // A muxer that never got a track refuses to stop.
    override fun finish() {
        if (started) muxer.stop()
    }

    override fun release() = muxer.release()
}

private class OggSink(private val writer: FileWriter, private val factory: OpusContainerFactory) : PacketSink {
    private var container: OpusContainer? = null
    private var granule: Long = 0

    override fun format(format: Any, codecConfig: ByteArray?) {
        val head: ByteArray = opusHead(checkNotNull(codecConfig) { "the Opus encoder gave no header" })
        container = factory.open(writer, head).orThrow()
    }

    override fun packet(bytes: ByteArray, presentationTimeUs: Long) {
        val stream: OpusContainer = checkNotNull(container) { "packet before the output format" }
        granule += opusPacketSamples(bytes)
        stream.write(bytes, granule).orThrow()
    }

    override fun finish() {
        val stream: OpusContainer = container ?: return
        stream.finish().orThrow()
    }

    override fun release() = Unit
}

/** The Ogg file could not be written: told apart from a failing codec, so that the file error reaches the app. */
private class ContainerWriteException(val error: FileError) : IOException("the Ogg stream cannot be written")

private fun <T> FileResult<T>.orThrow(): T = when (this) {
    is FileResult.Success -> value
    is FileResult.Failure -> throw ContainerWriteException(error)
}

private class MediaCodecEncoder(
    private val name: String,
    private val codec: CodecSession,
    private val sink: PacketSink,
    private val sampleRate: Int,
    private val channelCount: Int,
) : AudioEncoder {
    private var queuedFrames: Long = 0
    private var ended: Boolean = false
    private var closed: Boolean = false
    private var failed: Boolean = false

    override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> = guarded {
        val pcm = ByteArray(frames * channelCount * 2)
        for (i in 0 until frames * channelCount) {
            // The recorder hands over quantised audio, so this is exact.
            val value: Int = (samples[offset + i] * 32_768f).roundToInt().coerceIn(-32_768, 32_767)
            pcm[2 * i] = value.toByte()
            pcm[2 * i + 1] = (value shr 8).toByte()
        }
        feed(pcm, endOfStream = false)
    }

    override fun finish(): EncoderResult<Unit> {
        val result: EncoderResult<Unit> = guarded {
            feed(ByteArray(0), endOfStream = true)
            var stalls = 0
            while (!ended) {
                stalls = if (drainOne(END_WAIT_US)) 0 else stalls + 1
                check(stalls < END_STALL_LIMIT) { "the encoder does not end its stream" }
            }
            sink.finish()
        }
        close()
        return result
    }

    override fun abandon() {
        close()
    }

    private fun feed(pcm: ByteArray, endOfStream: Boolean) {
        var offset = 0
        var stalls = 0
        do {
            val timeUs: Long = queuedFrames * 1_000_000 / sampleRate
            val taken: Int = codec.queueInput(pcm, offset, pcm.size - offset, timeUs, endOfStream)
            var progressed: Boolean = taken >= 0
            if (taken >= 0) {
                offset += taken
                queuedFrames += taken / (2 * channelCount)
            }
            // Output is taken as it comes, or the codec runs out of input buffers.
            while (drainOne()) progressed = true
            stalls = if (progressed) 0 else stalls + 1
            check(stalls < STALL_LIMIT) { "the encoder takes no input" }
        } while (offset < pcm.size || (endOfStream && taken < 0))
    }

    private fun drainOne(timeoutUs: Long = 0): Boolean {
        if (ended) return false
        return when (val output: CodecOutput = codec.dequeueOutput(timeoutUs)) {
            CodecOutput.TryAgain -> false
            is CodecOutput.FormatChanged -> {
                sink.format(output.format, output.codecConfig)
                true
            }
            is CodecOutput.Packet -> {
                if (output.bytes.isNotEmpty()) sink.packet(output.bytes, output.presentationTimeUs)
                ended = output.endOfStream
                true
            }
        }
    }

    private inline fun guarded(block: () -> Unit): EncoderResult<Unit> {
        if (failed || closed) return failure()
        return try {
            block()
            EncoderResult.Success(Unit)
        } catch (@Suppress("SwallowedException") broken: IllegalStateException) {
            // MediaCodec.CodecException is an IllegalStateException.
            failed = true
            failure()
        } catch (unwritable: ContainerWriteException) {
            failed = true
            EncoderResult.Failure(OutputError.File(unwritable.error))
        } catch (@Suppress("SwallowedException") broken: IOException) {
            failed = true
            failure()
        } catch (@Suppress("SwallowedException") broken: IllegalArgumentException) {
            failed = true
            failure()
        }
    }

    private fun failure(): EncoderResult<Unit> = EncoderResult.Failure(OutputError.Encoder(name, platformCode = null))

    private fun close() {
        if (closed) return
        closed = true
        quietly { codec.release() }
        quietly { sink.release() }
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (@Suppress("SwallowedException") ignored: IllegalStateException) {
            // Releasing a broken codec or muxer has nothing left to report.
        }
    }
}

/**
 * How many 48 kHz samples an Opus packet decodes to, from its table-of-contents byte (RFC 6716, section 3.1). The
 * presentation time of a `MediaCodec` packet is that of its input and says nothing about its length.
 */
internal fun opusPacketSamples(packet: ByteArray): Int {
    val toc: Int = packet[0].toInt() and 0xFF
    val config: Int = toc shr 3
    val frameSamples: Int = when {
        config < 12 -> intArrayOf(480, 960, 1_920, 2_880)[config % 4] // SILK: 10, 20, 40, 60 ms
        config < 16 -> intArrayOf(480, 960)[config % 2] // hybrid: 10, 20 ms
        else -> intArrayOf(120, 240, 480, 960)[config % 4] // CELT: 2.5, 5, 10, 20 ms
    }
    val frames: Int = when (toc and 0x3) {
        0 -> 1
        1, 2 -> 2
        else -> {
            require(packet.size > 1) { "an Opus packet of several frames without their count" }
            packet[1].toInt() and 0x3F
        }
    }
    return frameSamples * frames
}

private const val MARKER_LENGTH: Int = 8
private const val MARKED_HEAD_OFFSET: Int = 2 * MARKER_LENGTH

/**
 * The bare `OpusHead` of a codec header. Some Android encoders hand it out wrapped: an `AOPUSHDR` marker, the length
 * of the head as 8 little-endian bytes, then the head followed by other marked blocks.
 */
internal fun opusHead(config: ByteArray): ByteArray {
    val marker: ByteArray = "AOPUSHDR".encodeToByteArray()
    val wrapped: Boolean = config.size >= MARKED_HEAD_OFFSET && marker.indices.all { config[it] == marker[it] }
    if (!wrapped) return config
    var length = 0L
    for (i in 0 until MARKER_LENGTH) {
        length = length or ((config[MARKER_LENGTH + i].toLong() and 0xFF) shl (8 * i))
    }
    require(length in 0..(config.size - MARKED_HEAD_OFFSET).toLong()) { "a broken Opus codec header" }
    return config.copyOfRange(MARKED_HEAD_OFFSET, MARKED_HEAD_OFFSET + length.toInt())
}
