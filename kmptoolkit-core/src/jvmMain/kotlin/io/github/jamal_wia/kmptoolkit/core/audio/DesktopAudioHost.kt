@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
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

/** An audio device of the machine. [name] is the operating system's own name for it. */
@ToolkitInternalApi
public class DesktopDevice(
    public val id: String,
    public val name: String,
    public val isInput: Boolean,
    public val isOutput: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is DesktopDevice &&
        id == other.id && name == other.name && isInput == other.isInput && isOutput == other.isOutput

    override fun hashCode(): Int = listOf(id, name, isInput, isOutput).hashCode()

    override fun toString(): String = "DesktopDevice(id=$id, name=$name, isInput=$isInput, isOutput=$isOutput)"
}

/** How the platform stores one sample; streams always hand the library interleaved `Float` values. */
@ToolkitInternalApi
public enum class DesktopSampleFormat { INT16, FLOAT32 }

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
 * What to open: [format] is what is wanted ([DesktopSampleFormat.FLOAT32] falls back to 16-bit when the device has no float
 * line), [deviceId] a [DesktopDevice.id] or `null` for the system default, [framesPerBuffer] the size of one block.
 */
@ToolkitInternalApi
public class DesktopStreamRequest(
    public val format: DesktopStreamFormat,
    public val deviceId: String? = null,
    public val framesPerBuffer: Int = format.sampleRate / 50,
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

    public class OtherProcess(public val pid: Long) : DesktopDeviceAudioTarget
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
}

/** A [DesktopAudioHost] failure. */
@ToolkitInternalApi
public class DesktopAudioException(
    public val error: DesktopAudioError,
    cause: Throwable? = null,
) : RuntimeException("desktop audio: $error", cause)

/** Receives captured sound on the stream's own thread; must not block for long. */
@ToolkitInternalApi
public interface DesktopCaptureSink {
    /**
     * [frames] frames of interleaved samples in `[-1, 1)` at the start of [buffer], which is reused after the call returns.
     * [captureTimeNanos] is the capture time of the first frame when the platform tells it, [platformGapFrames] the frames
     * the platform says it lost before this block.
     */
    public fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long)

    /** The stream died; no further [onAudio] follows. */
    public fun onError(error: DesktopAudioException)
}

/** Supplies the sound to play, on the stream's own thread; must not block for long. */
@ToolkitInternalApi
public interface DesktopRenderSource {
    /**
     * Fills up to [frames] interleaved frames at the start of [buffer] and returns how many it wrote; the rest is played
     * as silence.
     */
    public fun read(buffer: FloatArray, frames: Int): Int

    /** The stream died; no further [read] follows. */
    public fun onError(error: DesktopAudioException)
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
public interface DesktopCaptureStream : DesktopStream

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

/** The one place in the process that talks to the desktop audio system. Obtained from [desktopAudioHost]. */
@ToolkitInternalApi
public interface DesktopAudioHost {
    public val runtime: DesktopAudioRuntime

    /** Why the native host that was asked for could not load, `null` when it was not asked for or did load. */
    public val nativeFailure: Throwable?
        get() = null

    /** The devices as of the last look; the value is refreshed only while the flow is collected. */
    public val devices: StateFlow<List<DesktopDevice>>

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
}

/** A native [DesktopAudioHost] factory, implemented by the `ffm` compilation of this module and loaded by class name. */
@ToolkitInternalApi
public interface NativeAudioHostProvider {
    /** The native host for the operating system named [osName], or `null` when there is none for it. */
    public fun create(osName: String): DesktopAudioHost?
}

/**
 * The host of the process. With [preferNative] on a JDK 22+ runtime the native one is loaded; when there is none, or it
 * fails to load, the Java Sound host answers and [DesktopAudioHost.runtime] says so. The same instance is returned for
 * the same choice, because capture and playback must share one native host.
 */
@ToolkitInternalApi
public fun desktopAudioHost(preferNative: Boolean): DesktopAudioHost =
    if (preferNative) ProcessHosts.preferNative else ProcessHosts.javaSound
