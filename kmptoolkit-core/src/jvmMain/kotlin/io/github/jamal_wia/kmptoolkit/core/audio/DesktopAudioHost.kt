@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Which implementation of [DesktopAudioHost] serves. */
@ToolkitInternalApi
public enum class DesktopAudioRuntime {
    /** `javax.sound.sampled` only: microphone capture and playback, no native capability. */
    JAVA_SOUND_ONLY,
    NATIVE_MACOS,
    NATIVE_WINDOWS,
    NATIVE_LINUX,
}

/** What an audio device is, as far as the platform tells. */
@ToolkitInternalApi
public enum class DesktopDeviceKind { BUILT_IN, WIRED, USB, BLUETOOTH, LINE_IN, VIRTUAL, UNKNOWN }

/**
 * An audio device of the machine. [name] is the operating system's own name for it.
 *
 * [id] is what a native host takes from the system and keeps across restarts and replugging (CoreAudio device UID,
 * WASAPI endpoint id, PulseAudio name). Java Sound has no id: there it is the mixer name, numbered when two devices
 * share it, so removing one of two identical devices renumbers the other.
 *
 * [sampleRates] is empty and [maxChannelCount] `null` when the platform does not tell.
 */
@ToolkitInternalApi
public class DesktopDevice(
    public val id: String,
    public val name: String,
    public val isInput: Boolean,
    public val isOutput: Boolean,
    public val kind: DesktopDeviceKind = DesktopDeviceKind.UNKNOWN,
    public val isDefaultInput: Boolean = false,
    public val isDefaultOutput: Boolean = false,
    public val sampleRates: List<Int> = emptyList(),
    public val maxChannelCount: Int? = null,
) {
    private fun values(): List<Any?> =
        listOf(id, name, isInput, isOutput, kind, isDefaultInput, isDefaultOutput, sampleRates, maxChannelCount)

    override fun equals(other: Any?): Boolean = other is DesktopDevice && values() == other.values()

    override fun hashCode(): Int = values().hashCode()

    override fun toString(): String = "DesktopDevice(id=$id, name=$name, isInput=$isInput, isOutput=$isOutput, " +
        "kind=$kind, isDefaultInput=$isDefaultInput, isDefaultOutput=$isDefaultOutput)"
}

/** Voice processing a platform can do on a microphone. */
@ToolkitInternalApi
public enum class DesktopVoiceFeature { NOISE_SUPPRESSION, ECHO_CANCELLATION, GAIN_CONTROL, VOICE_ISOLATION }

/** Whether the user lets this process use the microphone. */
@ToolkitInternalApi
public enum class DesktopPermission { GRANTED, DENIED, NOT_DETERMINED, UNKNOWN }

/** Whether device audio can be captured, answered without opening anything. */
@ToolkitInternalApi
public class DesktopDeviceAudioSupport(
    public val status: Status,
    /** The operating-system version that would do, with [Status.OS_VERSION_TOO_OLD]. */
    public val minimumOsVersion: String? = null,
) {
    public enum class Status { SUPPORTED, UNKNOWN, UNSUPPORTED_RUNTIME, OS_VERSION_TOO_OLD, PLATFORM_CANNOT }

    override fun equals(other: Any?): Boolean = other is DesktopDeviceAudioSupport &&
        status == other.status && minimumOsVersion == other.minimumOsVersion

    override fun hashCode(): Int = listOf(status, minimumOsVersion).hashCode()

    override fun toString(): String = "DesktopDeviceAudioSupport($status, minimumOsVersion=$minimumOsVersion)"
}

/** How the platform stores one sample; streams always hand the library interleaved `Float` values. */
@ToolkitInternalApi
public enum class DesktopSampleFormat { INT16, INT24, INT32, FLOAT32 }

/** The format of a stream. */
@ToolkitInternalApi
public class DesktopStreamFormat(
    public val sampleRate: Int,
    public val channelCount: Int,
    public val sampleFormat: DesktopSampleFormat,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
        require(channelCount > 0) { "channelCount must be positive, was $channelCount" }
    }

    override fun equals(other: Any?): Boolean = other is DesktopStreamFormat &&
        sampleRate == other.sampleRate && channelCount == other.channelCount && sampleFormat == other.sampleFormat

    override fun hashCode(): Int = listOf(sampleRate, channelCount, sampleFormat).hashCode()

    override fun toString(): String = "DesktopStreamFormat($sampleRate Hz, $channelCount ch, $sampleFormat)"
}

/**
 * What to open: [format] is what is wanted ([DesktopSampleFormat.FLOAT32] falls back to an integer format when the device
 * has no float line), [deviceId] a [DesktopDevice.id] or `null` for the system default, [framesPerBuffer] the size of one block.
 *
 * [voice] is the processing wanted: on a capture, the features to apply to the microphone (only ones
 * [DesktopAudioHost.voiceFeatures] names); on a playback, a non-empty set says this is the output of a two-way
 * conversation, which a host whose echo canceller is one unit for both directions pairs with the processing capture.
 */
@ToolkitInternalApi
public class DesktopStreamRequest(
    public val format: DesktopStreamFormat,
    public val deviceId: String? = null,
    public val framesPerBuffer: Int = format.sampleRate / 50,
    public val voice: Set<DesktopVoiceFeature> = emptySet(),
    /** What a sound server shows the stream under, `null` for the program name. Only the Linux host has one. */
    public val applicationName: String? = null,
) {
    init {
        require(framesPerBuffer > 0) { "framesPerBuffer must be positive, was $framesPerBuffer" }
    }
}

/** The sound of the machine itself, as opposed to a microphone. */
@ToolkitInternalApi
public sealed interface DesktopDeviceAudioTarget {
    public data object WholeSystem : DesktopDeviceAudioTarget

    public data object OwnProcess : DesktopDeviceAudioTarget

    /**
     * The process [pid], with its children when [includeChildren]. A host that cannot capture what was asked answers
     * [DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT].
     */
    public class OtherProcess(public val pid: Long, public val includeChildren: Boolean = true) : DesktopDeviceAudioTarget
}

/** Why a host call or a running stream failed. */
@ToolkitInternalApi
public enum class DesktopAudioError {
    /** The capability needs the native host (JDK 22+ and a supported operating system). */
    UNSUPPORTED_RUNTIME,
    DEVICE_NOT_FOUND,
    UNSUPPORTED_FORMAT,

    /** The device is held by someone else. */
    BUSY,
    PERMISSION_DENIED,

    /** A running stream stopped delivering or accepting sound. */
    DEVICE_LOST,
    FAILED,

    /** The operating system has no way to do what was asked, as [DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT]. */
    PLATFORM_CANNOT,
}

/** A [DesktopAudioHost] failure. */
@ToolkitInternalApi
public class DesktopAudioException(
    public val error: DesktopAudioError,
    cause: Throwable? = null,
    /** The operating system's own error code (`OSStatus`, `HRESULT`, PulseAudio error), when it gave one. */
    public val platformCode: Long? = null,
) : RuntimeException("desktop audio: $error" + platformCode?.let { " ($it)" }.orEmpty(), cause)

/**
 * Receives captured sound on the stream's own thread; must not block for long.
 *
 * Every callback of a stream runs on a normal, not a real-time, thread and never concurrently with another one of the
 * same stream: a native host copies in its IO procedure into a preallocated ring and calls from a thread of its own,
 * and catches every `Throwable` in an upcall, since one that escapes ends the process.
 */
@ToolkitInternalApi
public interface DesktopCaptureSink {
    /**
     * [frames] frames of interleaved samples in `[-1, 1)` at the start of [buffer], which is reused after the call returns.
     * [captureTimeNanos] is the capture time of the first frame when the platform tells it, in the domain of
     * `System.nanoTime` (CoreAudio `mHostTime` through the mach timebase, the WASAPI performance-counter position,
     * PulseAudio's `pa_rtclock_now` minus the source latency; not its stream time). [platformGapFrames] is the frames
     * the platform says it lost before this block.
     */
    public fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long)

    /** The stream died; no further [onAudio] follows. */
    public fun onError(error: DesktopAudioException)

    /** The host moved the running stream to [device] on its own, as it follows the system default. */
    public fun onRouteChanged(device: DesktopDevice) {}

    /** The host restarted the stream on its own; about [gapFrames] frames are missing, 0 when it cannot tell. */
    public fun onRestarted(gapFrames: Long) {}
}

/** Supplies the sound to play, on the stream's own thread; must not block for long. Threading as for captures. */
@ToolkitInternalApi
public interface DesktopRenderSource {
    /**
     * Fills up to [frames] interleaved frames at the start of [buffer] and returns how many it wrote; the rest is played
     * as silence.
     */
    public fun read(buffer: FloatArray, frames: Int): Int

    /** The stream died; no further [read] follows. */
    public fun onError(error: DesktopAudioException)

    /** The host moved the running stream to [device] on its own. */
    public fun onRouteChanged(device: DesktopDevice) {}

    /** The host restarted the stream on its own; about [gapFrames] frames are missing, 0 when it cannot tell. */
    public fun onRestarted(gapFrames: Long) {}
}

/** An open stream. Safe to call from any thread, the sink's and source's included. */
@ToolkitInternalApi
public interface DesktopStream {
    /** What the device really delivers or accepts. */
    public val format: DesktopStreamFormat

    /** Starts, or resumes after [stop]. No effect on a running or closed stream. */
    public fun start()

    /**
     * Stops. When it returns, no callback is running or will run (unless it was called from a callback, which is then the
     * last one). Never throws.
     */
    public fun stop()

    /** Stops and releases the device. Idempotent, never throws. */
    public fun close()
}

/** A microphone or device-audio stream. */
@ToolkitInternalApi
public interface DesktopCaptureStream : DesktopStream {
    /** Which processing is on (`true`) or off (`false`), as the platform reads it back; a missing feature is unknown. */
    public val applied: StateFlow<Map<DesktopVoiceFeature, Boolean>>
        get() = NOTHING_TOLD

    /**
     * The rate the hardware runs at, which the OS converts to [format] where they differ; `null` where the host does
     * not tell.
     */
    public val deviceSampleRate: Int?
        get() = null

    /** The channel count of the hardware, `null` where the host does not tell. */
    public val deviceChannelCount: Int?
        get() = null

    /**
     * The [DesktopDevice.id] the system connected the stream to, which may not be the default although none was named;
     * `null` where the host does not tell. Safe to read from any thread.
     */
    public val connectedDeviceId: String?
        get() = null
}

private val NOTHING_TOLD: StateFlow<Map<DesktopVoiceFeature, Boolean>> = MutableStateFlow(emptyMap())

/** A playback stream. [stop] keeps the queued sound for the next [start]. */
@ToolkitInternalApi
public interface DesktopRenderStream : DesktopStream {
    /** Discards the sound that was queued and not yet played. */
    public fun flush()

    /**
     * How far the sound has got: of all the frames the source was asked for since the stream was opened (silence the
     * stream padded included), how many have left the device's queue, played or discarded by [flush]. It never
     * decreases, and advances only while the stream runs.
     */
    public val playedFrames: StateFlow<Long>

    /** Frames between [playedFrames] and the ear (mixer and device), as far as the platform tells; 0 when it does not. */
    public val latencyFrames: Long
        get() = 0L
}

/** An AAC (`.m4a`) file the platform is writing. Not thread-safe: one caller at a time. */
@ToolkitInternalApi
public interface DesktopAacWriter {
    /**
     * Encodes [frames] frames of interleaved samples that start at [offset] of [samples].
     *
     * @throws DesktopAudioException when the platform cannot, or the writer was finished.
     */
    public fun write(samples: FloatArray, offset: Int, frames: Int)

    /**
     * Writes the trailer and closes the file, which is playable only after this. No effect when already finished.
     *
     * @throws DesktopAudioException when the file could not be completed.
     */
    public fun finish()
}

/** The one place in the process that talks to the desktop audio system. Obtained from [desktopAudioHost]. */
@ToolkitInternalApi
public interface DesktopAudioHost {
    public val runtime: DesktopAudioRuntime

    /** Why the native host that was asked for could not load, `null` when it was not asked for or did load. */
    public val nativeFailure: Throwable?
        get() = null

    /**
     * The devices as of the last look. A host looks either while the flow is collected or on its own, so the value of a
     * flow nobody collects may be old.
     */
    public val devices: StateFlow<List<DesktopDevice>>

    /** The processing a microphone ([deviceId], `null` for the default) can be opened with; none on Java Sound. */
    public fun voiceFeatures(deviceId: String?): Set<DesktopVoiceFeature> = emptySet()

    /**
     * Whether [features], all of them out of [voiceFeatures], can be on with the others of those off. A host where some
     * come only together says `false` for a set that would switch on more than it names.
     */
    public fun offersVoiceCombination(deviceId: String?, features: Set<DesktopVoiceFeature>): Boolean = true

    /** The microphone permission now; [DesktopPermission.UNKNOWN] where the platform does not tell. */
    public fun permission(): DesktopPermission = DesktopPermission.UNKNOWN

    /** Asks the user where the platform can, and answers what [permission] is afterwards. */
    public suspend fun requestPermission(): DesktopPermission = permission()

    /** Whether [openDeviceAudio] can serve [target]. */
    public fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport =
        DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.UNSUPPORTED_RUNTIME)

    /** Opens a microphone. @throws DesktopAudioException when it cannot. */
    public fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream

    /** Opens a playback stream. @throws DesktopAudioException when it cannot. */
    public fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream

    /** Opens a capture of the machine's own sound. @throws DesktopAudioException when it cannot. */
    public fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream

    /**
     * Whether the system has the AAC encoder [createAacWriter] uses, asked without creating anything. A host that has
     * one on every system it runs on says `true`; what it cannot do at all is told by [runtime].
     */
    public fun aacAvailable(): Boolean = true

    /**
     * Creates the AAC file at [path], replacing what is there, with the platform's encoder. [bitRate] in bits per second,
     * `null` for the encoder's own choice.
     *
     * @throws DesktopAudioException when there is no encoder, or it refuses the format.
     */
    public fun createAacWriter(path: String, sampleRate: Int, channelCount: Int, bitRate: Int? = null): DesktopAacWriter =
        throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)
}

/** A native [DesktopAudioHost] factory, implemented by the `ffm` compilation of this module and loaded by class name. */
@ToolkitInternalApi
public interface NativeAudioHostProvider {
    /** The native host for the operating system named [osName], or `null` when there is none for it. */
    public fun create(osName: String): DesktopAudioHost?
}

/**
 * The host of the process. With [preferNative] on a JDK 22+ runtime the native one is loaded; when there is none, or it
 * fails to load, the Java Sound host answers and [DesktopAudioHost.runtime] says so. One that found no sound server is
 * tried again by a call ten seconds or more later. Once had, the same instance is returned for the same choice, because
 * capture and playback must share one native host.
 */
@ToolkitInternalApi
public fun desktopAudioHost(preferNative: Boolean): DesktopAudioHost =
    if (preferNative) ProcessHosts.preferNative else ProcessHosts.javaSound
