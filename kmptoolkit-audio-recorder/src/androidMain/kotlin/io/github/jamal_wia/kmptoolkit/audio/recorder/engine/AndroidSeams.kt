@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.os.Process
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/*
 * Every platform call of the Android capture engine sits behind one of these seams, so host tests drive fakes and no
 * verdict depends on a real device.
 */

/** A linear PCM encoding `AudioRecord` can deliver. */
internal enum class PcmEncoding(
    val precision: CapturePrecision,
    val bytesPerSample: Int,
    val minimumSdk: Int,
) {
    FLOAT32(CapturePrecision.FLOAT32, bytesPerSample = 4, minimumSdk = 23),
    INT32(CapturePrecision.INT32, bytesPerSample = 4, minimumSdk = 31),
    INT24_PACKED(CapturePrecision.INT24, bytesPerSample = 3, minimumSdk = 31),
    INT16(CapturePrecision.INT16, bytesPerSample = 2, minimumSdk = 3),
}

/**
 * What to build one record from. [source] is a `MediaRecorder.AudioSource` value and is null for playback capture,
 * which [playback] describes instead.
 */
internal class RecordSpec(
    val sampleRate: Int,
    val channelCount: Int,
    val encoding: PcmEncoding,
    val source: Int?,
    val playback: PlaybackCaptureSpec?,
    val privacySensitive: Boolean = false,
    val attributionTag: String? = null,
)

/** The playback to capture: the projection handle and the usage values of `AudioAttributes`. */
internal class PlaybackCaptureSpec(
    val projection: Any,
    val usages: List<Int>,
)

/** When a frame position of the record was captured. */
internal class RecordTimestamp(val framePosition: Long, val nanoTime: Long)

/**
 * One `AudioRecord`. A read blocks until data arrives and returns the number of values (bytes for [readBytes]) read,
 * or a negative `AudioRecord` error code. [stop] makes a blocked read return.
 */
internal interface AudioRecordPort {
    val sessionId: Int
    val isRecording: Boolean

    /** How many frames the platform buffers for this record before it has to drop audio. */
    val bufferFrames: Int

    /** The device the platform routes this record from, or null while it does not say. */
    val routedDeviceId: Int?

    /** The device-side sample rate of the active configuration (API 29), or null when the platform does not tell. */
    val deviceSampleRate: Int?

    /** Whether the platform silences this client right now; null before API 29 or when it cannot be read. */
    val isSilenced: Boolean?

    /**
     * The processing the platform says runs on this record (API 29); empty when it names none or does not tell. What a
     * vendor does in the HAL may not be listed.
     */
    val activeEffects: Set<ProcessingFeature>

    fun setRoutingListener(listener: (() -> Unit)?)

    /** Registers (or with null removes) the silencing callback; a no-op before API 29. */
    fun setSilenceListener(listener: ((silenced: Boolean) -> Unit)?)

    /** Pins the input to the device with this id, null to clear; false when the platform refuses. */
    fun setPreferredDevice(deviceId: Int?): Boolean

    /** Throws [IllegalStateException] when the platform refuses to start. */
    fun start()

    fun stop()

    fun release()

    fun readFloats(destination: FloatArray, length: Int): Int

    fun readShorts(destination: ShortArray, length: Int): Int

    /** Packed little-endian samples, for the 24 and 32 bit encodings. */
    fun readBytes(destination: ByteArray, length: Int): Int

    /** Null when the platform cannot say. */
    fun timestamp(): RecordTimestamp?
}

/** What building a record came to. */
internal sealed interface RecordCreation {
    class Created(val record: AudioRecordPort) : RecordCreation

    /** The platform does not offer this format. */
    data object FormatRefused : RecordCreation

    /** The format is offered, but no working record came up: the audio server failed or the projection is gone. */
    data object InitFailed : RecordCreation
}

/** Builds records and answers what the platform offers. */
internal interface RecordFactory {
    val sdk: Int

    fun hasRecordPermission(): Boolean

    /** Whether a phone call rings or is under way, as the audio mode says. */
    fun isInCall(): Boolean

    /** Whether the device declares an unprocessed input source. */
    fun supportsUnprocessedSource(): Boolean

    /** Whether the app's manifest declares [tag] with `<attribution>`; asked from API 31. */
    fun declaresAttribution(tag: String): Boolean

    /** Whether the platform answers a minimum buffer size for this format. */
    fun supports(sampleRate: Int, channelCount: Int, encoding: PcmEncoding): Boolean

    fun create(spec: RecordSpec): RecordCreation
}

/** Runs one reading step again and again on a thread of its own, until the step answers false. */
internal fun interface ReaderLoops {
    fun start(name: String, step: () -> Boolean): ReaderLoop
}

internal fun interface ReaderLoop {
    /**
     * Returns once the loop has ended, also when the caller is interrupted: what the loop uses is released right after.
     * The interrupt flag is kept. Callers first make the step answer false.
     */
    fun join()
}

/** The production loops: one plain thread each. */
internal object ThreadReaderLoops : ReaderLoops {
    override fun start(name: String, step: () -> Boolean): ReaderLoop {
        val thread = Thread(
            {
                // Ahead of ordinary work: audio not read in time is audio lost.
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                while (step()) {
                    // The step does the work.
                }
            },
            name,
        )
        thread.start()
        return ReaderLoop {
            // A sink that ends the recording from its own callback must not wait for itself.
            if (Thread.currentThread() !== thread) thread.joinThroughInterrupts()
        }
    }

    private fun Thread.joinThroughInterrupts() {
        var interrupted = false
        while (true) {
            try {
                join()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
