package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.nio.ByteBuffer

private const val DEQUEUE_TIMEOUT_US: Long = 10_000

/** The real codecs. */
internal object AndroidCodecs : CodecPort {
    override val sdk: Int get() = Build.VERSION.SDK_INT

    override fun hasEncoder(request: CodecRequest): Boolean = findEncoder(request) != null

    private fun findEncoder(request: CodecRequest): String? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format(request))

    override fun createEncoder(request: CodecRequest): CodecSession {
        // The very encoder the support answer found: the first one of the type may refuse this rate.
        val name: String = checkNotNull(findEncoder(request)) { "no encoder for the request" }
        val codec: MediaCodec = MediaCodec.createByCodecName(name)
        var started = false
        try {
            codec.configure(format(request), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            started = true
        } finally {
            if (!started) codec.release()
        }
        return AndroidCodecSession(codec)
    }

    override fun createMuxer(path: String): MuxerPort =
        AndroidMuxer(MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))

    private fun format(request: CodecRequest): MediaFormat =
        MediaFormat.createAudioFormat(request.mime, request.sampleRate, request.channelCount).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, request.bitRate)
            request.complexity?.let { setInteger(MediaFormat.KEY_COMPLEXITY, it) }
            if (request.mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        }
}

private class AndroidCodecSession(private val codec: MediaCodec) : CodecSession {
    private val info: MediaCodec.BufferInfo = MediaCodec.BufferInfo()

    override fun queueInput(
        pcm: ByteArray,
        offset: Int,
        length: Int,
        presentationTimeUs: Long,
        endOfStream: Boolean,
    ): Int {
        val index: Int = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (index < 0) return -1
        val buffer: ByteBuffer = checkNotNull(codec.getInputBuffer(index))
        buffer.clear()
        val taken: Int = minOf(length, buffer.remaining())
        buffer.put(pcm, offset, taken)
        val flags: Int = if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
        codec.queueInputBuffer(index, 0, taken, presentationTimeUs, flags)
        return taken
    }

    override fun dequeueOutput(timeoutUs: Long): CodecOutput {
        val index: Int = codec.dequeueOutputBuffer(info, timeoutUs)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format: MediaFormat = codec.outputFormat
            return CodecOutput.FormatChanged(format, format.getByteBuffer("csd-0")?.let { bytesOf(it) })
        }
        if (index < 0) return CodecOutput.TryAgain
        val buffer: ByteBuffer = checkNotNull(codec.getOutputBuffer(index))
        // The codec header travels in the output format; the muxers must not get it as a sample.
        val isHeader: Boolean = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val bytes = ByteArray(if (isHeader) 0 else info.size)
        buffer.position(info.offset)
        buffer.get(bytes)
        val end: Boolean = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        codec.releaseOutputBuffer(index, false)
        return CodecOutput.Packet(bytes, info.presentationTimeUs, end)
    }

    override fun release() = codec.release()

    private fun bytesOf(buffer: ByteBuffer): ByteArray {
        val copy: ByteBuffer = buffer.duplicate()
        return ByteArray(copy.remaining()).also { copy.get(it) }
    }
}

private class AndroidMuxer(private val muxer: MediaMuxer) : MuxerPort {
    private var track: Int = 0
    private val info: MediaCodec.BufferInfo = MediaCodec.BufferInfo()

    override fun start(format: Any) {
        track = muxer.addTrack(format as MediaFormat)
        muxer.start()
    }

    override fun write(bytes: ByteArray, presentationTimeUs: Long) {
        info.set(0, bytes.size, presentationTimeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, ByteBuffer.wrap(bytes), info)
    }

    override fun stop() = muxer.stop()

    override fun release() = muxer.release()
}
