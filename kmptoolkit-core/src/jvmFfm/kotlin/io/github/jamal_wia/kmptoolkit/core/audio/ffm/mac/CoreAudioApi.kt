package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.MemorySegment

/** `AVAuthorizationStatus`. */
internal const val AUTHORIZATION_NOT_DETERMINED: Int = 0
internal const val AUTHORIZATION_RESTRICTED: Int = 1
internal const val AUTHORIZATION_DENIED: Int = 2
internal const val AUTHORIZATION_AUTHORIZED: Int = 3

/** A device as CoreAudio describes it. [handle] is the `AudioObjectID`, valid while the device stays. */
internal class MacDevice(
    val handle: Int,
    val device: DesktopDevice,
    val nominalRate: Int,
    val inputChannels: Int,
    /** A private aggregate: the tap of this library or the voice unit's own, which is no device to offer. */
    val hidden: Boolean = false,
)

/** What to open on a device. [sampleRate] and [channelCount] are the format of the samples handed over. */
internal class MacUnitSpec(
    val device: Int,
    val input: Boolean,
    val sampleRate: Int,
    val channelCount: Int,
    /** The processing wanted; anything here means the voice-processing unit. */
    val voice: Set<DesktopVoiceFeature> = emptySet(),
    /** The output of the voice-processing unit, which is its echo reference; 0 when there is none. */
    val echoDevice: Int = 0,
    /** What the voice-processing unit plays there, silence when `null`. */
    val echo: MacEcho? = null,
)

/** No host time was told with an IO cycle. */
internal const val NO_HOST_TIME: Long = Long.MIN_VALUE

/**
 * The IO procedure of a unit, called on the system's real-time thread: it copies and returns. [samples] holds [frames]
 * interleaved `Float` frames, to be read on input and filled on output; it is not valid after the call.
 */
internal fun interface MacIo {
    /**
     * [hostTimeNanos] is when the first frame was captured or will be played, [NO_HOST_TIME] when the system does not
     * tell. Not nullable, so that nothing is boxed on the real-time thread.
     */
    fun process(samples: MemorySegment, frames: Int, hostTimeNanos: Long)

    /** An input cycle of [frames] frames could not be handed over. Real-time thread. */
    fun lost(frames: Int) = Unit

    /** The unit would not hand over a cycle of [frames] frames it announced. Real-time thread. */
    fun refused(frames: Int) = Unit
}

/** An initialised, not yet started, unit or device IO procedure. No call of this throws after it was made. */
internal interface MacUnit {
    val sampleRate: Int
    val channelCount: Int

    /** Frames between the IO procedure and the air: device latency, safety offset and buffer. */
    val latencyFrames: Long

    /** @return 0, or the `OSStatus` the system refused with. */
    fun start(): Int

    /** When it returns, the IO procedure is not running. */
    fun stop()

    fun dispose()

    /** Whether what was opened still stands as opened: a tap ends with its aggregate or with its format. */
    val serves: Boolean get() = true

    /** Frames of one IO cycle of the device, at [sampleRate]; 0 when the system does not tell. */
    val ioFrames: Int get() = 0

    /** The output of a voice-processing unit, 0 for any other unit. */
    val echoDevice: Int get() = 0

    /** [latencyFrames] and [ioFrames] of the voice unit's output, in frames of its [MacEcho]. */
    val echoLatencyFrames: Long get() = 0L
    val echoIoFrames: Int get() = 0

    /** Which processing is on, as read back. */
    fun applied(): Map<DesktopVoiceFeature, Boolean> = emptyMap()
}

/**
 * The system's sample rate converter (`AudioConverter`) over interleaved `Float` frames, for one stream. Used by one
 * thread at a time. A failing call throws `DesktopAudioException`.
 */
internal interface MacRateConverter {
    /** The frames that come out for [frames] more input frames; fewer at the start, while the filter fills. */
    fun convert(samples: FloatArray, frames: Int): FloatArray

    /** What the converter still holds. [reset] has to follow before the next [convert]. */
    fun flush(): FloatArray

    fun reset()

    fun dispose()
}

/** An AAC file being written; every call returns 0 or the `OSStatus` of the failure. */
internal interface MacAacFile {
    fun write(samples: FloatArray, offset: Int, frames: Int): Int

    /** Writes the trailer and closes. */
    fun close(): Int
}

/**
 * Every call into macOS, so that the host above it runs against a fake. Opening calls throw
 * `DesktopAudioException` with the `OSStatus` as its platform code.
 */
internal interface CoreAudioApi {
    /** The handles of all devices, empty when the system does not answer. */
    fun deviceHandles(): List<Int>

    /** `null` when the device is gone or is neither input nor output. */
    fun describe(handle: Int): MacDevice?

    /** The handle of the default device, 0 for none. */
    fun defaultDevice(input: Boolean): Int

    fun isAlive(handle: Int): Boolean

    fun openUnit(spec: MacUnitSpec, io: MacIo): MacUnit

    /** @throws DesktopAudioException with `UNSUPPORTED_FORMAT` when the system has no such conversion. */
    fun createRateConverter(inputRate: Int, outputRate: Int, channelCount: Int): MacRateConverter

    /** A process tap on an aggregate device; the unit reports the tap's own format. */
    fun openTap(target: DesktopDeviceAudioTarget, io: MacIo): MacUnit

    fun microphoneAuthorization(): Int

    /**
     * Whether the main bundle of the process is an application whose `Info.plist` has no [key], a usage description:
     * macOS ends such a process when it asks for what [key] describes. `false` for a JVM that is not packaged, where the
     * application responsible for it, a terminal or an IDE, is the one asked and cannot be read.
     */
    fun lacksUsageDescription(key: String): Boolean

    /** Asks the user; [done] runs on a system thread. */
    fun requestMicrophone(done: (Boolean) -> Unit)

    fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): MacAacFile
}
