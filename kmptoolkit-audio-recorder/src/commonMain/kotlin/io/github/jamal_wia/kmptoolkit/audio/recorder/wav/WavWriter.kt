package io.github.jamal_wia.kmptoolkit.audio.recorder.wav

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions

/**
 * Writes one WAV file as audio arrives. The header is exact after every successful [write], so a process that dies
 * leaves a standard file that loses at most the last buffer.
 *
 * Not thread-safe: one owner. Every call does blocking I/O. After the first failed [write] every later one returns that
 * same failure and writes nothing; [finish] still keeps what was confirmed. Nothing throws except
 * [IllegalArgumentException] for malformed arguments. There is no `close`: call [finish] to keep the recording or
 * [abandon] to delete it.
 *
 * The writer holds the file, not the name: if the path is replaced or deleted while it is open, writes go on into the
 * file that was opened (see `FileWriter` for Windows).
 *
 * @since 8.0.0
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface WavWriter {
    public val path: String

    public val format: PcmFormat

    /** Audio bytes written successfully. */
    public val dataBytes: Long

    /** Frames written successfully. */
    public val frames: Long

    /**
     * Appends [length] interleaved samples from [offset], converted by the rule of [WavCodec].
     *
     * @throws IllegalArgumentException when the range does not fit [samples] or is not whole frames.
     */
    public fun write(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): WavResult<Unit>

    /**
     * Makes the header exact, syncs as [durability] says and closes. After a failed write it still does so for what
     * was confirmed and returns that first failure. A second call returns the first result again.
     */
    public fun finish(durability: Durability = Durability.Synced): WavResult<Unit>

    /** Closes and deletes the file. Does nothing after a successful [finish] or a previous call. */
    public fun abandon(): FileResult<Unit>
}

/**
 * Creates the WAV file at [path] with [options] (protection, ownership, whether to replace) as a header with no audio
 * and opens it for writing.
 *
 * On iOS a recording that goes on after the screen locks needs [options] with
 * `FileProtection.CompleteUnlessOpen` or `CompleteUntilFirstUserAuthentication`.
 *
 * @since 8.0.0
 */
public fun openWavWriter(
    files: FileAccess,
    path: String,
    format: PcmFormat,
    options: WriteOptions = WriteOptions(),
): WavResult<WavWriter> = openWavWriter(files, path, format, options, WavCodec.maxDataBytes(format))

/** [openWavWriter] with a smaller size limit, for tests and for splitting. */
internal fun openWavWriter(
    files: FileAccess,
    path: String,
    format: PcmFormat,
    options: WriteOptions,
    maxDataBytes: Long,
): WavResult<WavWriter> {
    // Created and written through one handle: a protected file could not be opened again while the device is locked.
    val file: FileWriter = when (val created = files.createWriter(path, options)) {
        is FileResult.Failure -> return WavResult.Failure(WavError.File(created.error))
        is FileResult.Success -> created.value
    }
    val header: FileResult<Long> = file.append(WavCodec.header(format, 0))
    if (header is FileResult.Failure) {
        file.close()
        files.delete(path)
        return WavResult.Failure(WavError.File(header.error))
    }
    val limit: Long = maxDataBytes / WavCodec.blockAlign(format) * WavCodec.blockAlign(format)
    return WavResult.Success(DefaultWavWriter(files, file, format, limit))
}

@OptIn(ToolkitInheritanceApi::class)
private class DefaultWavWriter(
    private val files: FileAccess,
    private val file: FileWriter,
    override val format: PcmFormat,
    private val maxDataBytes: Long,
) : WavWriter {
    override val path: String get() = file.path

    override var dataBytes: Long = 0L
        private set

    override val frames: Long get() = dataBytes / WavCodec.blockAlign(format)

    private val headerBytes: Long = WavCodec.headerBytes(format).toLong()
    private var failure: WavError? = null
    private var finished: WavResult<Unit>? = null
    private var abandoned: FileResult<Unit>? = null
    private var encoded: ByteArray = ByteArray(0)
    private val field: ByteArray = ByteArray(4)

    override fun write(samples: FloatArray, offset: Int, length: Int): WavResult<Unit> {
        require(offset >= 0 && length >= 0 && offset <= samples.size - length) {
            "range offset=$offset length=$length does not fit size ${samples.size}"
        }
        require(length % format.channelCount == 0) { "length must be whole frames, was $length samples" }
        if (finished != null || abandoned != null) return WavResult.Failure(WavError.Closed)
        failure?.let { return WavResult.Failure(it) }
        val bytes: Long = length.toLong() * WavCodec.bytesPerSample(format)
        if (bytes > maxDataBytes - dataBytes) {
            return WavResult.Failure(WavError.SizeLimitReached(dataBytes, maxDataBytes))
        }
        if (length == 0) return WavResult.Success(Unit)
        val pad: Int = ((dataBytes + bytes) and 1L).toInt()
        val total: Int = bytes.toInt() + pad
        if (encoded.size < total) encoded = ByteArray(total)
        encode(samples, offset, length)
        if (pad == 1) encoded[total - 1] = 0
        // At the end of the audio, not of the file: this overwrites the pad byte or what a failed write left.
        val written: FileResult<Unit> = file.writeAt(headerBytes + dataBytes, encoded, 0, total)
        if (written is FileResult.Failure) return fail(written.error)
        dataBytes += bytes
        val patched: FileError? = patchSizes()
        return if (patched == null) WavResult.Success(Unit) else fail(patched)
    }

    override fun finish(durability: Durability): WavResult<Unit> {
        finished?.let { return it }
        if (abandoned != null) return WavResult.Failure(WavError.Closed)
        val patched: FileError? = patchSizes()
        val synced: FileError? = (file.sync(durability) as? FileResult.Failure)?.error
        val closed: FileError? = (file.close() as? FileResult.Failure)?.error
        val error: WavError? = failure ?: (patched ?: synced ?: closed)?.let { WavError.File(it) }
        val result: WavResult<Unit> = if (error == null) WavResult.Success(Unit) else WavResult.Failure(error)
        finished = result
        return result
    }

    override fun abandon(): FileResult<Unit> {
        abandoned?.let { return it }
        if (finished is WavResult.Success) return FileResult.Success(Unit)
        file.close()
        val result: FileResult<Unit> = files.delete(path)
        abandoned = result
        return result
    }

    private fun fail(error: FileError): WavResult<Unit> {
        val first: WavError = WavError.File(error)
        failure = first
        return WavResult.Failure(first)
    }

    private fun encode(samples: FloatArray, offset: Int, length: Int) {
        when (format.sampleFormat) {
            SampleFormat.INT16 -> WavCodec.encodePcm16(samples, offset, length, encoded)
            SampleFormat.INT24 -> WavCodec.encodePcm24(samples, offset, length, encoded)
            SampleFormat.FLOAT32 -> for (index in 0 until length) {
                val sample: Float = samples[offset + index]
                val value: Float = if (sample.isNaN()) 0f else sample.coerceIn(-1f, 1f)
                putLe32(encoded, index * 4, value.toRawBits().toLong())
            }
        }
    }

    /** Writes the size fields for [dataBytes]; returns the error, if any. */
    private fun patchSizes(): FileError? {
        put(4L, WavCodec.riffSize(format, dataBytes))?.let { return it }
        if (format.sampleFormat == SampleFormat.FLOAT32) {
            put(WavCodec.factOffset(), frames)?.let { return it }
        }
        return put(headerBytes - 4, dataBytes)
    }

    private fun put(position: Long, value: Long): FileError? {
        putLe32(field, 0, value)
        return (file.writeAt(position, field) as? FileResult.Failure)?.error
    }

    private fun putLe32(target: ByteArray, at: Int, value: Long) {
        for (byte in 0 until 4) target[at + byte] = (value shr (8 * byte)).toByte()
    }
}
