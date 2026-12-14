@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_available
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_channels
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_create
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_formats
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_read
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_release
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_sample_rate
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_tap_mix
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.asset
import platform.AVFoundation.audioMix
import platform.AVFoundation.tracksWithMediaType
import kotlin.coroutines.resume

/** Room for two seconds of stereo at 48 kHz; the mixer tap drains it several times a second. */
private const val RING_SAMPLES: Int = 2 * 48_000 * 2

/** Interleaved Float32 audio a player of the suite is playing. */
@ToolkitInternalApi
public class AppAudioFrames(
    public val samples: FloatArray,
    public val frames: Int,
    public val sampleRate: Int,
    public val channelCount: Int,
)

/** One consumer of the players' audio. Not for realtime threads: [drain] allocates what it hands over. */
@ToolkitInternalApi
public interface AppAudioSubscription {
    /** Hands over what the players have played since the last call. [source] tells the players apart. */
    public fun drain(onAudio: (source: Any, audio: AppAudioFrames) -> Unit)

    /** Ends the subscription. Idempotent. */
    public fun close()
}

/** The ring one processing tap writes into; this side holds a reference until [release]. */
internal class TapRing(val handle: COpaquePointer) {

    fun drain(): AppAudioFrames? {
        val formats: Int = kmpt_ring_formats(handle)
        val available: Int = kmpt_ring_available(handle)
        if (available <= 0) return null
        val samples = FloatArray(available)
        val read: Int = samples.usePinned { kmpt_ring_read(handle, it.addressOf(0), available) }
        if (read <= 0) return null
        val channels: Int = kmpt_ring_channels(handle)
        // The format changed while reading: what was read cannot be told apart, so it is dropped.
        if (kmpt_ring_formats(handle) != formats) return null
        return AppAudioFrames(
            samples = if (read == available) samples else samples.copyOf(read),
            frames = read / channels,
            sampleRate = kmpt_ring_sample_rate(handle),
            channelCount = channels,
        )
    }

    fun release() {
        kmpt_ring_release(handle)
    }

    companion object {
        fun create(capacity: Int = RING_SAMPLES): TapRing? = kmpt_ring_create(capacity)?.let(::TapRing)
    }
}

/**
 * How the audio of an `AVPlayer`, which does not pass through the shared audio engine, reaches app-audio capture.
 * A player calls [follow] for every item it plays; while somebody listens, the item carries a processing tap.
 * Streamed (HLS) items have no track to tap and are not heard.
 *
 * The tap only copies samples into a preallocated ring of its own; the subscriber takes them from there on a
 * thread of its choosing. There is one consumer at a time: two subscribers would split the audio between them.
 */
@ToolkitInternalApi
public object AppAudioBus {

    private val subscribers: MutableStateFlow<Int> = MutableStateFlow(0)

    /** Guards [rings], so that a ring is not released while it is read. Never taken on a render thread. */
    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private val rings: MutableList<TapRing> = mutableListOf()

    public fun subscribe(): AppAudioSubscription {
        // What played before this subscription is not its audio.
        drain { _, _ -> }
        subscribers.update { it + 1 }
        return object : AppAudioSubscription {
            private var closed = false

            override fun drain(onAudio: (source: Any, audio: AppAudioFrames) -> Unit) {
                if (!closed) this@AppAudioBus.drain(onAudio)
            }

            override fun close() {
                if (closed) return
                closed = true
                subscribers.update { it - 1 }
            }
        }
    }

    private fun drain(onAudio: (source: Any, audio: AppAudioFrames) -> Unit) {
        lock.exclusive {
            rings.forEach { ring: TapRing -> ring.drain()?.let { onAudio(ring, it) } }
        }
    }

    internal fun register(ring: TapRing) {
        lock.exclusive { rings.add(ring) }
    }

    internal fun retire(ring: TapRing) {
        lock.exclusive { if (rings.remove(ring)) ring.release() }
    }

    /**
     * Taps [item] while the bus has a subscriber. Call on the main thread; the returned function, also called there,
     * ends it and removes the tap.
     */
    public fun follow(item: AVPlayerItem): () -> Unit {
        var tapped: TapRing? = null
        fun untap() {
            val ring: TapRing = tapped ?: return
            tapped = null
            item.audioMix = null
            retire(ring)
        }
        val job: Job = CoroutineScope(Dispatchers.Main.immediate).launch {
            subscribers.map { it > 0 }.distinctUntilChanged().collectLatest { listening: Boolean ->
                if (!listening) return@collectLatest untap()
                val track: AVAssetTrack = audioTrack(item.asset) ?: return@collectLatest
                val ring: TapRing = TapRing.create() ?: return@collectLatest
                val mix = kmpt_tap_mix(track, ring.handle)
                if (mix == null) {
                    ring.release()
                    return@collectLatest
                }
                register(ring)
                tapped = ring
                item.audioMix = mix
            }
        }
        return {
            job.cancel()
            untap()
        }
    }

    private suspend fun audioTrack(asset: AVAsset): AVAssetTrack? = suspendCancellableCoroutine { continuation ->
        asset.loadValuesAsynchronouslyForKeys(listOf("tracks")) {
            // The system calls this on a queue of its own.
            continuation.resume(asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as AVAssetTrack?)
        }
    }
}
