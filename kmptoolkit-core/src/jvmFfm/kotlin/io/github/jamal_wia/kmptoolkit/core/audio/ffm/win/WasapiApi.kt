package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.MemorySegment

/** An active audio endpoint with the format its engine mixes in. */
internal class WinEndpoint(val device: DesktopDevice, val mixRate: Int, val mixChannels: Int)

/** Where a client takes its sound from, or plays it to. */
internal sealed interface WinSource {
    /** A device endpoint; with [loopback] what the output device plays. */
    class Endpoint(val id: String, val loopback: Boolean = false) : WinSource

    /** What the process [pid] and its children play, whatever device they use. */
    class Process(val pid: Long) : WinSource
}

/**
 * What to open. The stream is shared mode, interleaved 32-bit float at [sampleRate] and [channelCount]; the system
 * converts to and from its mix format. A non-empty [voice] opens the voice capture DSP instead: mono, at one of
 * [VOICE_RATES].
 */
internal class WinClientSpec(
    val source: WinSource,
    val input: Boolean,
    val sampleRate: Int,
    val channelCount: Int,
    val bufferFrames: Int,
    val voice: Set<DesktopVoiceFeature> = emptySet(),
    /**
     * A stream of a call. Every other one asks the system not to turn other sound down for it
     * (`SetDuckingPreference`).
     */
    val conversation: Boolean = false,
    /** A microphone without the driver's and the system's processing, where the device can give that. */
    val raw: Boolean = false,
)

/** The rates the voice capture DSP can give. */
internal val VOICE_RATES: List<Int> = listOf(8_000, 11_025, 16_000, 22_050)

/** How long a stream thread sleeps without an event; a loopback has none while nothing plays. */
internal const val EVENT_PERIOD_MILLIS: Int = 100

/** An auto-reset event: what a stream thread sleeps on, set by the system or by [set]. */
internal interface WinSignal {
    fun set()

    /** Returns when the signal was set, or after [millis] without it. */
    fun await(millis: Int = EVENT_PERIOD_MILLIS)

    fun close()
}

/** A client of one source. Used by one thread at a time; failures are [io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException]. */
internal interface WinClient {
    val sampleRate: Int
    val channelCount: Int

    /** How long the stream thread sleeps when the system does not wake it. */
    val pollMillis: Int get() = EVENT_PERIOD_MILLIS

    fun start()

    /** The output a voice client's echo canceller has to listen to, `null` for none. Only while stopped. */
    fun listenTo(outputId: String?) = Unit

    /** Never throws. */
    fun stop()

    /** Never throws. */
    fun dispose()
}

/** Takes one captured packet. */
internal fun interface WinPackets {
    /**
     * [samples] holds [frames] interleaved floats and is valid during the call only. [timeNanos] is in the domain of
     * `System.nanoTime`; [devicePosition] is the position of the first frame in the device's own count. Returns `false`
     * to stop the read.
     */
    fun packet(
        samples: MemorySegment,
        frames: Int,
        timeNanos: Long?,
        devicePosition: Long?,
        discontinuity: Boolean,
    ): Boolean
}

internal interface WinCaptureClient : WinClient {
    /** Discards what was captured and not yet read; only while stopped. Never throws. */
    fun reset() = Unit

    /** Hands over every packet that is waiting; returns at once when there is none. */
    fun read(packets: WinPackets)

    /** Which processing is on or off, as read back; empty without processing. */
    fun applied(): Map<DesktopVoiceFeature, Boolean> = emptyMap()
}

internal interface WinRenderClient : WinClient {
    val bufferFrames: Int
    val latencyFrames: Long

    /** Frames written and not yet taken by the device. */
    fun queuedFrames(): Int

    /** Queues [frames] frames of [samples]; they must fit in the buffer. */
    fun write(samples: FloatArray, frames: Int)

    /** Discards what is queued; only while stopped. */
    fun reset()
}

/** An AAC file being written; the calls return an `HRESULT`, 0 or more for success. */
internal interface WinAacFile {
    fun write(samples: FloatArray, offset: Int, frames: Int): Int

    fun close(): Int
}

/** The system calls of the Windows host. */
internal interface WasapiApi {
    fun endpoints(): List<WinEndpoint>

    /** The active endpoint [id] of one direction, `null` when there is none; no other endpoint is opened for it. */
    fun endpoint(id: String, input: Boolean): WinEndpoint?

    /**
     * The id of the default endpoint, `null` when there is none. With [communications] the one the user chose for
     * calls, which conversations open; otherwise the one everything else uses.
     */
    fun defaultEndpointId(input: Boolean, communications: Boolean = false): String?

    fun isActive(id: String): Boolean

    /** Whether the system still knows the endpoint [id], active or not. */
    fun exists(id: String): Boolean

    /** The clock the packets are timed with, that of `System.nanoTime`. */
    fun nanoTime(): Long = System.nanoTime()

    fun signal(): WinSignal

    /** [signal] is set by the system when a packet is ready. */
    fun openCapture(spec: WinClientSpec, signal: WinSignal): WinCaptureClient

    /** [signal], when given, is set by the system when there is room. */
    fun openRender(spec: WinClientSpec, signal: WinSignal?): WinRenderClient

    fun hasVoiceCapture(): Boolean

    fun microphonePermission(): DesktopPermission

    /** The Windows build number, 0 when it cannot be read. */
    fun osBuild(): Int

    /** Whether there is a Media Foundation with an AAC encoder; editions without the media features have none. */
    fun hasAacEncoder(): Boolean

    fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bytesPerSecond: Int): WinAacFile
}
