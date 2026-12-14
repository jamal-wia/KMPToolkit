package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

/** `pa_port_available_t`. */
internal const val PORT_AVAILABLE_UNKNOWN: Int = 0
internal const val PORT_AVAILABLE_NO: Int = 1
internal const val PORT_AVAILABLE_YES: Int = 2

/** A sink or source as the sound server describes it. [monitorName] is the source that records a sink. */
internal class PulseNode(
    val name: String,
    val description: String,
    val isSink: Boolean,
    /** A source that only repeats what a sink plays. */
    val isMonitor: Boolean,
    val monitorName: String?,
    val sampleRate: Int,
    val channelCount: Int,
    val bus: String?,
    val formFactor: String?,
    val deviceClass: String?,
    /** The connector in use, such as `analog-output-headphones`; `null` for a node without ports. */
    val activePort: String? = null,
    /** `pa_channel_position_t` of every channel, `null` when not told. */
    val channelMap: IntArray? = null,
    /** Whether something is in [activePort], `PORT_AVAILABLE_UNKNOWN` where the hardware cannot tell. */
    val portAvailable: Int = PORT_AVAILABLE_UNKNOWN,
)

/** The nodes of the server and its defaults at one moment. */
internal class PulseSnapshot(val nodes: List<PulseNode>, val defaultSink: String?, val defaultSource: String?)

/**
 * What to connect. [device] is a node name, `null` for the server default; a stream with [pinned] set dies with its
 * node instead of being moved by the server.
 */
internal class PulseStreamSpec(
    val capture: Boolean,
    val device: String?,
    val pinned: Boolean,
    val sampleRate: Int,
    val channelCount: Int,
    val framesPerBuffer: Int,
    /** The application and stream name; the server remembers volume and device by it. */
    val name: String,
    /** `media.role`, `null` for none. */
    val role: String? = null,
    /** The positions of the channels, taken as they are, neither remapped nor mixed; `null` for the server's choice. */
    val channelMap: IntArray? = null,
    /** How much a capture asks the server to send at a time. */
    val fragmentFrames: Int = framesPerBuffer,
) {
    fun on(node: String): PulseStreamSpec = PulseStreamSpec(
        capture, node, pinned, sampleRate, channelCount, framesPerBuffer, name, role, channelMap, fragmentFrames,
    )
}

/**
 * The next piece of a capture: [length] interleaved values, [samples] `null` for a hole the server reports.
 * [ageMicros] is how long ago its first frame was captured, `null` while the server has not told.
 */
internal class PulseFragment(val samples: FloatArray?, val length: Int, val ageMicros: Long?)

/**
 * One connected, corked stream of 32-bit float samples. Everything but [wake] is called by one thread at a time; only
 * [wake] may be called concurrently with them. Nothing here throws once the stream was opened.
 */
internal interface PulseStream {
    /** The node the server has connected the stream to now. */
    val deviceName: String?

    /** Asks the server what the node the stream is on looks like now, `null` when it does not tell. */
    fun node(): PulseNode?

    /**
     * Exchanges data with the server, waiting at most [timeoutMillis] when there is nothing to do, or until [wake].
     *
     * @return 0, or the `pa_error` code of a stream or connection that died.
     */
    fun iterate(timeoutMillis: Int): Int

    fun wake()

    /** Pauses the flow of sound, keeping what is queued; `false` resumes it. */
    fun cork(corked: Boolean)

    /** Discards what is queued. */
    fun flush()

    /** Takes the next captured fragment, `null` when none is waiting. */
    fun peek(): PulseFragment?

    /** How many interleaved values the server would take now. */
    fun writableSamples(): Int

    /** Queues the first [count] values of [samples]; returns 0 or a `pa_error` code. */
    fun write(samples: FloatArray, count: Int): Int

    /** Time between a value written now and the moment it is heard, `null` while the server has not told. */
    fun latencyMicros(): Long?

    /** Disconnects and frees; nothing may be called afterwards. */
    fun dispose()
}

/** The PulseAudio client library (PipeWire serves the same protocol). */
internal interface PulseApi {
    /** @throws io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException when there is no server. */
    fun snapshot(): PulseSnapshot

    /** @throws io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException when the server refuses. */
    fun open(spec: PulseStreamSpec): PulseStream
}
