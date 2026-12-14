package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.files.Durability
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where the audio of one recording goes: any combination of a live stream, files and processors. The level is
 * always available.
 *
 * @throws IllegalArgumentException when all three are empty, or two outputs, files or processors, share an [OutputId].
 * @since 8.0.0
 */
public class RecordingOutputs(
    public val stream: StreamOutput? = null,
    public val files: List<FileOutput> = emptyList(),
    public val processors: List<ProcessorOutput> = emptyList(),
) {
    init {
        require(stream != null || files.isNotEmpty() || processors.isNotEmpty()) {
            "at least one of stream, files or processors is required"
        }
        val ids: List<OutputId> = files.map { it.id } + processors.map { it.id }
        require(ids.distinct().size == ids.size) { "outputs must have distinct ids" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is RecordingOutputs && stream == other.stream && files == other.files &&
            processors == other.processors

    override fun hashCode(): Int = 31 * (31 * (stream?.hashCode() ?: 0) + files.hashCode()) + processors.hashCode()

    override fun toString(): String = "RecordingOutputs(stream=$stream, files=$files, processors=$processors)"
}

/**
 * The live stream of [PreparedRecording.audio] and [AudioRecorder.audio].
 *
 * @param bufferedChunks chunks each collector may fall behind before the oldest are lost; at least 1. It counts in
 *   addition to the chunks of the pre-roll and of the sound that fired a [StartTrigger.OnSound], which arrive at once.
 * @throws IllegalArgumentException when [bufferedChunks] is below 1.
 * @since 8.0.0
 */
public class StreamOutput(public val bufferedChunks: Int = 32) {
    init {
        require(bufferedChunks >= 1) { "bufferedChunks must be at least 1, was $bufferedChunks" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is StreamOutput && bufferedChunks == other.bufferedChunks

    override fun hashCode(): Int = bufferedChunks

    override fun toString(): String = "StreamOutput(bufferedChunks=$bufferedChunks)"
}

/**
 * A file output.
 *
 * @since 8.0.0
 */
public abstract class FileOutput internal constructor() {
    /** Names this output in events and results. */
    public abstract val id: OutputId

    /** Where to write; null generates a name from [RecordingStorage], [id] and the part. */
    public abstract val path: String?
}

/**
 * A lossless WAV file of exactly the delivered values; its header is exact after every write and it rolls over to a
 * new part at 4 GiB.
 *
 * @param backlog audio the writer may fall behind before the output fails.
 * @throws IllegalArgumentException when [path] is blank or [backlog] is not positive.
 * @since 8.0.0
 */
public class WavOutput(
    override val id: OutputId = OutputId("wav"),
    override val path: String? = null,
    public val durability: Durability = Durability.Buffered,
    public val backlog: Duration = 30.seconds,
) : FileOutput() {
    init {
        requireFileArguments(path, backlog)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is WavOutput && id == other.id && path == other.path &&
            durability == other.durability && backlog == other.backlog

    override fun hashCode(): Int {
        var result: Int = id.hashCode()
        result = 31 * result + (path?.hashCode() ?: 0)
        result = 31 * result + durability.hashCode()
        return 31 * result + backlog.hashCode()
    }

    override fun toString(): String = "WavOutput(id=$id, path=$path, durability=$durability, backlog=$backlog)"
}

/**
 * A compressed file, written only when asked for.
 *
 * @param backlog audio the encoder may fall behind before the output fails.
 * @throws IllegalArgumentException when [path] is blank or [backlog] is not positive.
 * @since 8.0.0
 */
public class EncodedOutput(
    override val id: OutputId,
    public val codec: Codec,
    override val path: String? = null,
    public val backlog: Duration = 30.seconds,
) : FileOutput() {
    init {
        requireFileArguments(path, backlog)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is EncodedOutput && id == other.id && codec == other.codec && path == other.path &&
            backlog == other.backlog

    override fun hashCode(): Int {
        var result: Int = id.hashCode()
        result = 31 * result + codec.hashCode()
        result = 31 * result + (path?.hashCode() ?: 0)
        return 31 * result + backlog.hashCode()
    }

    override fun toString(): String = "EncodedOutput(id=$id, codec=$codec, path=$path, backlog=$backlog)"
}

private fun requireFileArguments(path: String?, backlog: Duration) {
    require(path == null || path.isNotBlank()) { "path must be null or non-blank" }
    require(backlog > Duration.ZERO) { "backlog must be positive, was $backlog" }
}

/**
 * Name of an output inside one recording.
 *
 * @throws IllegalArgumentException when [value] is blank.
 * @since 8.0.0
 */
@JvmInline
public value class OutputId(public val value: String) {
    init {
        require(value.isNotBlank()) { "OutputId must not be blank" }
    }
}

/**
 * A codec and its settings.
 *
 * @since 8.0.0
 */
public abstract class Codec internal constructor() {
    /**
     * AAC-LC in MPEG-4 (.m4a).
     *
     * @param bitRate bits per second per channel, 16000..320000.
     */
    public class Aac(public val bitRate: Int = 128_000) : Codec() {
        init {
            require(bitRate in 16_000..320_000) { "bitRate must be in 16000..320000, was $bitRate" }
        }

        override fun equals(other: Any?): Boolean = this === other || other is Aac && bitRate == other.bitRate
        override fun hashCode(): Int = bitRate
        override fun toString(): String = "Codec.Aac(bitRate=$bitRate)"
    }

    /**
     * Opus in Ogg (.opus). Android and iOS encode it with the system codec; on desktop it needs `OpusEncoding` of the
     * `kmptoolkit-audio-recorder-opus` artifact passed to `createAudioRecorder`.
     *
     * @param bitRate bits per second, 6000..510000.
     * @param complexity 0..10.
     */
    public class Opus(
        public val bitRate: Int = 32_000,
        public val application: OpusApplication = OpusApplication.AUDIO,
        public val complexity: Int = 10,
    ) : Codec() {
        init {
            require(bitRate in 6_000..510_000) { "bitRate must be in 6000..510000, was $bitRate" }
            require(complexity in 0..10) { "complexity must be in 0..10, was $complexity" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Opus && bitRate == other.bitRate && application == other.application &&
                complexity == other.complexity

        override fun hashCode(): Int = 31 * (31 * bitRate + application.hashCode()) + complexity

        override fun toString(): String =
            "Codec.Opus(bitRate=$bitRate, application=$application, complexity=$complexity)"
    }

    /**
     * FLAC (.flac), lossless, available on every platform.
     *
     * @param compressionLevel 0..8.
     */
    public class Flac(public val compressionLevel: Int = 5) : Codec() {
        init {
            require(compressionLevel in 0..8) { "compressionLevel must be in 0..8, was $compressionLevel" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Flac && compressionLevel == other.compressionLevel

        override fun hashCode(): Int = compressionLevel
        override fun toString(): String = "Codec.Flac(compressionLevel=$compressionLevel)"
    }
}

/**
 * What an Opus encoder is tuned for.
 *
 * @since 8.0.0
 */
public enum class OpusApplication { VOIP, AUDIO, LOW_DELAY }

/**
 * An [AudioProcessor] as an output of a recording, named like any other so that its failure can be told apart.
 *
 * @since 8.0.0
 */
public class ProcessorOutput(
    public val id: OutputId,
    public val processor: AudioProcessor,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ProcessorOutput && id == other.id && processor == other.processor

    override fun hashCode(): Int = 31 * id.hashCode() + processor.hashCode()

    override fun toString(): String = "ProcessorOutput(id=$id, processor=$processor)"
}

/**
 * Consumer code that sees every chunk, in order, on the recorder's pipeline thread. It must not block for long,
 * because that delays the other outputs. A thrown exception ends this processor with
 * [RecordingEvent.OutputFailed] and the recording continues.
 *
 * @since 8.0.0
 */
public fun interface AudioProcessor {
    public fun process(chunk: AudioChunk)
}
