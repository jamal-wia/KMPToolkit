@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val MONO: PcmFormat = PcmFormat(48_000, 1, SampleFormat.INT16)

private class FakeCodecs : CodecPort {
    override var sdk: Int = 34
    var listed: (CodecRequest) -> Boolean = { true }

    /** Input buffers free right now; -1 answers from queueInput once exhausted. */
    var freeInputs: Int = Int.MAX_VALUE
    var bufferBytes: Int = Int.MAX_VALUE
    var breaks: Boolean = false
    val log: MutableList<String> = mutableListOf()
    val input: MutableList<Byte> = mutableListOf()
    val times: MutableList<Long> = mutableListOf()
    val outputs: ArrayDeque<CodecOutput> = ArrayDeque()
    var packet: ByteArray = byteArrayOf(1)
    var codecConfig: ByteArray = byteArrayOf(9)
    var requested: CodecRequest? = null

    /** How many waits for output come back empty before the end of the stream shows. */
    var slowEnd: Int = 0

    override fun hasEncoder(request: CodecRequest): Boolean = listed(request)

    override fun createEncoder(request: CodecRequest): CodecSession {
        log.add("encoder(${request.mime},${request.sampleRate},${request.channelCount},${request.bitRate})")
        requested = request
        outputs.add(CodecOutput.FormatChanged("format", codecConfig))
        return object : CodecSession {
            override fun queueInput(
                pcm: ByteArray,
                offset: Int,
                length: Int,
                presentationTimeUs: Long,
                endOfStream: Boolean,
            ): Int {
                check(!breaks) { "codec broke" }
                if (freeInputs <= 0) return -1
                freeInputs--
                val taken = minOf(length, bufferBytes)
                input.addAll(pcm.copyOfRange(offset, offset + taken).toList())
                if (taken > 0) {
                    times.add(presentationTimeUs)
                    outputs.add(CodecOutput.Packet(packet, presentationTimeUs, endOfStream = false))
                }
                if (endOfStream) outputs.add(CodecOutput.Packet(ByteArray(0), presentationTimeUs, endOfStream = true))
                return taken
            }

            override fun dequeueOutput(timeoutUs: Long): CodecOutput {
                val next: CodecOutput = outputs.firstOrNull() ?: return CodecOutput.TryAgain
                if (next is CodecOutput.Packet && next.endOfStream) {
                    // A slow encoder answers only a caller that waits.
                    if (timeoutUs == 0L) return CodecOutput.TryAgain
                    if (slowEnd > 0) {
                        slowEnd--
                        return CodecOutput.TryAgain
                    }
                }
                return outputs.removeFirst()
            }

            override fun release() {
                log.add("codec.release")
            }
        }
    }

    override fun createMuxer(path: String): MuxerPort = object : MuxerPort {
        override fun start(format: Any) {
            log.add("muxer.start($path,$format)")
        }

        override fun write(bytes: ByteArray, presentationTimeUs: Long) {
            log.add("muxer.write($presentationTimeUs)")
        }

        override fun stop() {
            log.add("muxer.stop")
        }

        override fun release() {
            log.add("muxer.release")
        }
    }
}

private class NoWriter : FileWriter {
    override val path: String = "take.opus"
    override val size: Long = 0

    override fun append(bytes: ByteArray, offset: Int, length: Int): FileResult<Long> = error("unused")

    override fun writeAt(position: Long, bytes: ByteArray, offset: Int, length: Int): FileResult<Unit> =
        error("unused")

    override fun sync(durability: Durability): FileResult<Unit> = error("unused")

    override fun close(): FileResult<Unit> = error("unused")
}

class AndroidEncodersTest {

    private val codecs = FakeCodecs()

    private fun port(opus: OpusContainerFactory? = null) = AndroidEncoderPort(codecs, opus)

    private fun aac(): AudioEncoder =
        assertIs<EncoderResult.Success<AudioEncoder>>(
            port().open(Codec.Aac(), MONO, EncoderTarget.Path("take.m4a")),
        ).value

    @Test
    fun `aac writes exact pcm through the muxer and finishes the file`() {
        codecs.bufferBytes = 2
        val encoder = aac()

        val encoded = encoder.encode(floatArrayOf(9f, -1f, 0.5f), offset = 1, frames = 2)
        val finished = encoder.finish()

        assertIs<EncoderResult.Success<Unit>>(encoded)
        assertIs<EncoderResult.Success<Unit>>(finished)
        assertEquals(listOf<Byte>(0, -128, 0, 64), codecs.input)
        // One frame per buffer: 1/48000 s apart.
        assertEquals(listOf(0L, 20L), codecs.times)
        assertEquals(
            listOf(
                "encoder(audio/mp4a-latm,48000,1,128000)",
                "muxer.start(take.m4a,format)",
                "muxer.write(0)",
                "muxer.write(20)",
                "muxer.stop",
                "codec.release",
                "muxer.release",
            ),
            codecs.log,
        )
    }

    @Test
    fun `a codec that breaks or takes no input is an encoder failure`() {
        val broken = aac()
        codecs.breaks = true
        val first = broken.encode(floatArrayOf(0f), 0, 1)
        codecs.breaks = false
        codecs.freeInputs = 0
        codecs.outputs.clear()
        val stuck = aac()
        codecs.outputs.clear()
        val second = stuck.encode(floatArrayOf(0f), 0, 1)

        assertIs<OutputError.Encoder>(assertIs<EncoderResult.Failure>(first).error)
        assertIs<OutputError.Encoder>(assertIs<EncoderResult.Failure>(second).error)
        assertIs<EncoderResult.Failure>(broken.encode(floatArrayOf(0f), 0, 1))
    }

    @Test
    fun `an encoder that is slow to end its stream is waited for`() {
        codecs.slowEnd = 150
        val encoder: AudioEncoder = aac()

        assertIs<EncoderResult.Success<Unit>>(encoder.finish())

        assertTrue("muxer.stop" in codecs.log)
    }

    @Test
    fun `abandon releases codec and muxer once`() {
        val encoder = aac()

        encoder.abandon()
        encoder.abandon()

        assertEquals(1, codecs.log.count { it == "codec.release" })
        assertEquals(1, codecs.log.count { it == "muxer.release" })
    }

    @Test
    fun `support comes from the codec list, the version and the container`() {
        codecs.listed = { it.sampleRate == 48_000 }
        val factory = OpusContainerFactory { _, _ -> FileResult.Failure(FileError.NoSpace("take.opus")) }

        assertEquals(Support.Supported, port().support(Codec.Aac(), MONO))
        assertEquals(
            UnsupportedCode.COMBINATION_NOT_OFFERED,
            assertIs<Support.No>(port().support(Codec.Aac(), PcmFormat(11_025, 1, SampleFormat.INT16))).reason.code,
        )
        assertEquals(
            UnsupportedCode.OPTIONAL_MODULE_MISSING,
            assertIs<Support.No>(port().support(Codec.Opus(), MONO)).reason.code,
        )
        assertEquals(Support.Supported, port(factory).support(Codec.Opus(), MONO))
        assertEquals(
            UnsupportedCode.PLATFORM_CANNOT,
            assertIs<Support.No>(port().support(Codec.Flac(), MONO)).reason.code,
        )
        codecs.sdk = 28
        assertEquals(
            UnsupportedCode.OS_VERSION_TOO_OLD,
            assertIs<Support.No>(port(factory).support(Codec.Opus(), MONO)).reason.code,
        )
    }

    @Test
    fun `a full disk under the Opus stream is reported as a file error`() {
        val error = FileError.NoSpace("take.opus")
        val factory = OpusContainerFactory { _, _ ->
            FileResult.Success(
                object : OpusContainer {
                    override fun write(packet: ByteArray, endFrames: Long): FileResult<Unit> = FileResult.Failure(error)

                    override fun finish(): FileResult<Unit> = FileResult.Failure(error)
                },
            )
        }
        codecs.packet = byteArrayOf(0xF0.toByte())
        val encoder = assertIs<EncoderResult.Success<AudioEncoder>>(
            port(factory).open(Codec.Opus(), MONO, EncoderTarget.Writer(NoWriter())),
        ).value

        val result: EncoderResult<Unit> = encoder.encode(FloatArray(480), 0, 480)

        assertEquals(OutputError.File(error), assertIs<EncoderResult.Failure>(result).error)
        encoder.abandon()
    }

    @Test
    fun `opus packets go to the container with their end position at 48 kHz`() {
        val written: MutableList<Long> = mutableListOf()
        var head: List<Byte> = emptyList()
        var finished = false
        val factory = OpusContainerFactory { _, header ->
            head = header.toList()
            FileResult.Success(
                object : OpusContainer {
                    override fun write(packet: ByteArray, endFrames: Long): FileResult<Unit> {
                        written.add(endFrames)
                        return FileResult.Success(Unit)
                    }

                    override fun finish(): FileResult<Unit> = FileResult.Success(Unit).also { finished = true }
                },
            )
        }
        // CELT, one frame of 10 ms, whatever the rate of the input.
        codecs.packet = byteArrayOf(0xF0.toByte())
        val encoder = assertIs<EncoderResult.Success<AudioEncoder>>(
            port(factory).open(
                Codec.Opus(complexity = 4),
                PcmFormat(16_000, 1, SampleFormat.INT16),
                EncoderTarget.Writer(NoWriter()),
            ),
        ).value

        encoder.encode(FloatArray(160), 0, 160)
        encoder.encode(FloatArray(160), 0, 160)
        encoder.finish()

        assertEquals(listOf<Byte>(9), head)
        assertEquals(listOf(480L, 960L), written)
        assertEquals(4, codecs.requested?.complexity)
        assertTrue(finished)
    }

    @Test
    fun `the length of an opus packet comes from its table of contents`() {
        fun samples(vararg bytes: Int): Int = opusPacketSamples(ByteArray(bytes.size) { bytes[it].toByte() })

        assertEquals(480, samples(0x00)) // SILK 10 ms
        assertEquals(2_880, samples(0x18)) // SILK 60 ms
        assertEquals(960, samples(0x68)) // hybrid 20 ms
        assertEquals(120, samples(0x80)) // CELT 2.5 ms
        assertEquals(960, samples(0x02)) // two SILK frames of 10 ms
        assertEquals(1_440, samples(0x03, 3)) // three counted frames
    }

    @Test
    fun `a wrapped opus header is unwrapped`() {
        val head: ByteArray = "OpusHead".encodeToByteArray()
        val length = byteArrayOf(head.size.toByte(), 0, 0, 0, 0, 0, 0, 0)
        val wrapped: ByteArray = "AOPUSHDR".encodeToByteArray() + length + head + "AOPUSDLY".encodeToByteArray()

        assertEquals(head.toList(), opusHead(wrapped).toList())
        assertEquals(head.toList(), opusHead(head).toList())
    }

    @Test
    fun `the aac encoder is asked for the per-channel rate times the channels`() {
        port().open(Codec.Aac(bitRate = 64_000), PcmFormat(48_000, 2, SampleFormat.INT16), EncoderTarget.Path("a.m4a"))

        assertEquals(128_000, codecs.requested?.bitRate)
    }
}
