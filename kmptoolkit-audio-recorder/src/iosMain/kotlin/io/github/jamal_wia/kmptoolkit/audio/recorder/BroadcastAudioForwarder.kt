@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.kAudioFormatFlagIsBigEndian
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsNonInterleaved
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMAudioFormatDescriptionGetStreamBasicDescription
import platform.CoreMedia.CMBlockBufferRefVar
import platform.CoreMedia.CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer
import platform.CoreMedia.CMSampleBufferGetFormatDescription
import platform.CoreMedia.CMSampleBufferGetNumSamples
import platform.CoreMedia.CMSampleBufferRef
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.NSProcessInfo
import platform.ReplayKit.RPSampleBufferType
import platform.ReplayKit.RPSampleBufferTypeAudioApp
import platform.ReplayKit.RPSampleBufferTypeAudioMic
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * The extension side of [BroadcastAudioChannel]: create one in an `RPBroadcastSampleHandler`, pass it every audio
 * sample buffer and call [broadcastFinished] at the end. The app records them with
 * [AudioSources.Companion.broadcastExtension].
 *
 * Calls come from one thread at a time, as ReplayKit delivers. While it forwards, the object also writes a heartbeat
 * the app reads to tell a silent broadcast from a dead one; [broadcastFinished] ends it. Nothing here throws: without access to the App Group,
 * or for a sample format it does not read, the audio is dropped.
 *
 * The files [outputs] asks for are written here too, whether or not the app runs; see [BroadcastOutputs]. A file that
 * cannot be written is given up and the forwarding goes on; an app recording from the channel is told with
 * [RecordingEvent.ExtensionFileFailed].
 *
 * @since 8.0.0
 */
public class BroadcastAudioForwarder internal constructor(
    private val channel: BroadcastAudioChannel,
    outputs: BroadcastOutputs,
    private val directory: () -> String?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = ::uptimeNanos,
    fileAccess: FileAccess = createFileAccess(),
    startMillis: Long = epochMillis(),
    maxWavDataBytes: Long? = null,
) {
    public constructor(
        channel: BroadcastAudioChannel,
        outputs: BroadcastOutputs = BroadcastOutputs(),
    ) : this(channel, outputs, { appGroupDirectory(channel.appGroupIdentifier) })

    /**
     * For a Swift `RPBroadcastSampleHandler`, which can build neither a `Duration` nor use default arguments: the
     * channel of [appGroupIdentifier] with its default name and ring, and the files the extension writes itself.
     */
    public constructor(
        appGroupIdentifier: String,
        writeWav: Boolean,
        writeFlac: Boolean,
    ) : this(BroadcastAudioChannel(appGroupIdentifier), BroadcastOutputs(wav = writeWav, flac = writeFlac))

    // Guarded by `lock`.
    private val files: BroadcastFiles =
        BroadcastFiles(fileAccess, outputs, channel.channelName, startMillis, directory, maxWavDataBytes)

    /** The heartbeat runs on another thread than ReplayKit's calls. */
    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`, as are the three below and `files`.
    private var heartbeat: Job? = null
    private val sessionId: Long = Random.nextLong()
    private val writers: MutableMap<BroadcastTrack, BroadcastRingWriter> = mutableMapOf()
    private var formatGeneration: Long = 0
    private var finished: Boolean = false

    /**
     * Call with every `audioApp` and `audioMic` sample buffer; other types are ignored. The buffer is used during the
     * call only. From Swift: `forward(sampleBuffer: Unmanaged.passUnretained(sampleBuffer).toOpaque(),
     * type: Int64(sampleBufferType.rawValue))`.
     */
    public fun forward(sampleBuffer: CMSampleBufferRef, type: RPSampleBufferType) {
        val track: BroadcastTrack = when (type) {
            RPSampleBufferTypeAudioApp -> BroadcastTrack.APP_AUDIO
            RPSampleBufferTypeAudioMic -> BroadcastTrack.MICROPHONE
            else -> return
        }
        val block: PcmBlock = decode(sampleBuffer) ?: return
        write(track, block)
    }

    /** Tells the app the broadcast is over. Idempotent; later buffers are dropped. */
    public fun broadcastFinished() {
        lock.exclusive {
            finished = true
            heartbeat?.cancel()
            // The files first: a failure to close one still reaches the app through the ring.
            files.finish()
            reportFileFailure()
            writers.values.forEach { it.finish() }
            writers.clear()
        }
    }

    internal fun write(track: BroadcastTrack, block: PcmBlock) {
        lock.exclusive { writeLocked(track, block) }
    }

    private fun beat() {
        lock.exclusive {
            val now: Long = clock()
            writers.values.forEach { it.beat(now) }
        }
    }

    private fun writeLocked(track: BroadcastTrack, block: PcmBlock) {
        if (finished) return
        files.write(track, block)
        var writer: BroadcastRingWriter? = writers[track]
        if (writer == null || writer.sampleRate != block.sampleRate || writer.channelCount != block.channelCount) {
            val folder: String = directory() ?: return
            val capacity: Long =
                (channel.ringDuration.toDouble(DurationUnit.SECONDS) * block.sampleRate).toLong().coerceAtLeast(1)
            // A new format starts a new ring, which the reader tells by its id.
            writer = BroadcastRingWriter.create(
                ringPath(folder, channel.channelName, track),
                block.sampleRate,
                block.channelCount,
                capacity,
                sessionId + formatGeneration++,
                clock(),
            ) ?: return
            writers[track] = writer
            if (heartbeat == null) {
                heartbeat = CoroutineScope(dispatcher).launch {
                    while (isActive) {
                        delay(HEARTBEAT)
                        beat()
                    }
                }
            }
        }
        reportFileFailure()
        writer.write(block.samples, block.frames)
    }

    private fun reportFileFailure() {
        if (files.failed) writers.values.forEach { it.markFileFailed() }
    }

    /** The most audio bytes one WAV file of [format] gets before the next part starts. */
    internal fun wavLimit(format: PcmFormat): Long = files.wavLimit(format)

    private fun decode(sampleBuffer: CMSampleBufferRef): PcmBlock? = memScoped {
        val description = CMSampleBufferGetFormatDescription(sampleBuffer) ?: return null
        val format = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointed ?: return null
        val frames: Int = CMSampleBufferGetNumSamples(sampleBuffer).toInt()
        val channels: Int = format.mChannelsPerFrame.toInt()
        if (format.mFormatID != kAudioFormatLinearPCM || frames <= 0 || channels !in 1..2) return null
        val planar: Boolean = format.mFormatFlags and kAudioFormatFlagIsNonInterleaved != 0u
        val buffers: Int = if (planar) channels else 1
        // Room for two buffers: the list type has one built in.
        val storage = alloc(sizeOf<AudioBufferList>() * 2, 8)
        val list: AudioBufferList = storage.reinterpret<AudioBufferList>()
        val retained: CMBlockBufferRefVar = alloc()
        val status: Int = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer,
            null,
            list.ptr,
            (sizeOf<AudioBufferList>() * 2).toULong(),
            null,
            null,
            0u,
            retained.ptr,
        )
        if (status != 0) return null
        try {
            val planes: List<ByteArray> = (0 until buffers).map { index: Int ->
                val buffer = list.mBuffers[index]
                val data = buffer.mData?.reinterpret<ByteVar>() ?: return null
                ByteArray(buffer.mDataByteSize.toInt()) { data[it] }
            }
            decodePcm(
                planes = planes,
                frames = frames,
                channelCount = channels,
                bitsPerSample = format.mBitsPerChannel.toInt(),
                isFloat = format.mFormatFlags and kAudioFormatFlagIsFloat != 0u,
                isBigEndian = format.mFormatFlags and kAudioFormatFlagIsBigEndian != 0u,
            )?.let { PcmBlock(it, frames, channels, format.mSampleRate.toInt()) }
        } finally {
            retained.value?.let { CFRelease(it) }
        }
    }
}

private val HEARTBEAT: Duration = 500.milliseconds

private fun epochMillis(): Long = (NSDate().timeIntervalSince1970 * 1_000).toLong()

/** Nanoseconds since boot, the same clock in the extension and the app. */
internal fun uptimeNanos(): Long = (NSProcessInfo.processInfo.systemUptime * 1e9).toLong()

/** Interleaved Float32 audio as it goes into the ring. */
internal class PcmBlock(val samples: FloatArray, val frames: Int, val channelCount: Int, val sampleRate: Int)

/**
 * Linear PCM of 16-bit integers or 32-bit floats as interleaved Float32. [planes] holds one array per channel, or a
 * single interleaved one. `null` for other sample sizes or short data.
 */
internal fun decodePcm(
    planes: List<ByteArray>,
    frames: Int,
    channelCount: Int,
    bitsPerSample: Int,
    isFloat: Boolean,
    isBigEndian: Boolean,
): FloatArray? {
    val size: Int = bitsPerSample / 8
    if (!(isFloat && size == 4) && !(!isFloat && size == 2)) return null
    val perPlane: Int = channelCount / planes.size
    if (planes.any { it.size < frames * perPlane * size }) return null
    return FloatArray(frames * channelCount) { sample: Int ->
        val plane: ByteArray = if (planes.size == 1) planes[0] else planes[sample % channelCount]
        val at: Int = (if (planes.size == 1) sample else sample / channelCount) * size
        var bits = 0
        for (index in 0 until size) {
            val shift: Int = 8 * (if (isBigEndian) size - 1 - index else index)
            bits = bits or ((plane[at + index].toInt() and 0xFF) shl shift)
        }
        if (isFloat) Float.fromBits(bits) else bits.toShort() / 32768f
    }
}

internal fun appGroupDirectory(identifier: String): String? =
    NSFileManager.defaultManager.containerURLForSecurityApplicationGroupIdentifier(identifier)?.path
