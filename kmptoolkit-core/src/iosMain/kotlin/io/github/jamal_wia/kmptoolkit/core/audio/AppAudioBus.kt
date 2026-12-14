@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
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
import platform.AVFoundation.AVMutableAudioMix
import platform.AVFoundation.AVMutableAudioMixInputParameters
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.asset
import platform.AVFoundation.audioMix
import platform.AVFoundation.tracksWithMediaType
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsNonInterleaved
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.MediaToolbox.MTAudioProcessingTapCallbacks
import platform.MediaToolbox.MTAudioProcessingTapCreate
import platform.MediaToolbox.MTAudioProcessingTapGetSourceAudio
import platform.MediaToolbox.MTAudioProcessingTapGetStorage
import platform.MediaToolbox.MTAudioProcessingTapRef
import platform.MediaToolbox.MTAudioProcessingTapRefVar
import platform.MediaToolbox.kMTAudioProcessingTapCallbacksVersion_0
import platform.MediaToolbox.kMTAudioProcessingTapCreationFlag_PostEffects
import kotlin.coroutines.resume

/** Interleaved Float32 audio a player of the suite is playing. */
@ToolkitInternalApi
public class AppAudioFrames(
    public val samples: FloatArray,
    public val frames: Int,
    public val sampleRate: Int,
    public val channelCount: Int,
)

/** Receives player audio on the system\x27s audio threads; it must not block. [source] tells the players apart. */
@ToolkitInternalApi
public fun interface AppAudioListener {
    public fun onAudio(source: Any, audio: AppAudioFrames)
}

/**
 * How the audio of an `AVPlayer`, which does not pass through the shared audio engine, reaches app-audio capture.
 * A player calls [follow] for every item it plays; while somebody listens, the item carries a processing tap.
 * Streamed (HLS) items have no track to tap and are not heard.
 */
@ToolkitInternalApi
public object AppAudioBus {

    private val listeners: MutableStateFlow<List<AppAudioListener>> = MutableStateFlow(emptyList())

    /** Returns the function that ends the subscription. */
    public fun subscribe(listener: AppAudioListener): () -> Unit {
        listeners.update { it + listener }
        return { listeners.update { it - listener } }
    }

    internal fun deliver(source: Any, audio: AppAudioFrames) {
        listeners.value.forEach { it.onAudio(source, audio) }
    }

    /**
     * Taps [item] while the bus has a listener. Call on the main thread; the returned function, also called there, ends
     * it and removes the tap.
     */
    public fun follow(item: AVPlayerItem): () -> Unit {
        var tapped = false
        fun untap() {
            if (tapped) item.audioMix = null
            tapped = false
        }
        val job: Job = CoroutineScope(Dispatchers.Main.immediate).launch {
            listeners.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { listening: Boolean ->
                if (!listening) return@collectLatest untap()
                val track: AVAssetTrack = audioTrack(item.asset) ?: return@collectLatest
                val mix: AVMutableAudioMix = tapMix(track) ?: return@collectLatest
                item.audioMix = mix
                tapped = true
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

    private fun tapMix(track: AVAssetTrack): AVMutableAudioMix? = memScoped {
        val context: StableRef<TapContext> = StableRef.create(TapContext())
        val callbacks: MTAudioProcessingTapCallbacks = alloc<MTAudioProcessingTapCallbacks>().apply {
            version = kMTAudioProcessingTapCallbacksVersion_0
            clientInfo = context.asCPointer()
            init = staticCFunction(::initTap)
            finalize = staticCFunction(::finalizeTap)
            prepare = staticCFunction(::prepareTap)
            unprepare = null
            process = staticCFunction(::processTap)
        }
        val created: MTAudioProcessingTapRefVar = alloc()
        val status: Int = MTAudioProcessingTapCreate(
            null,
            callbacks.ptr,
            kMTAudioProcessingTapCreationFlag_PostEffects,
            created.ptr,
        )
        val tap: MTAudioProcessingTapRef? = created.value
        if (status != 0 || tap == null) {
            context.dispose()
            return null
        }
        val parameters = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(track)
        parameters.setAudioTapProcessor(tap)
        // The parameters retain the tap; finalize runs when they let it go.
        CFRelease(tap)
        AVMutableAudioMix.audioMix().apply { setInputParameters(listOf(parameters)) }
    }
}

/** What one tap knows of its audio; written by prepare and read by process, which the system does not overlap. */
internal class TapContext {
    var sampleRate: Int = 0
    var channelCount: Int = 0
    var planar: Boolean = true
    var readable: Boolean = false

    @OptIn(ToolkitInternalApi::class)
    fun interleaved(list: AudioBufferList, frames: Int): AppAudioFrames? {
        val channels: Int = channelCount
        val samples = FloatArray(frames * channels)
        if (planar) {
            if (list.mNumberBuffers.toInt() < channels) return null
            for (channel in 0 until channels) {
                val data = list.mBuffers[channel].mData?.reinterpret<FloatVar>() ?: return null
                for (frame in 0 until frames) samples[frame * channels + channel] = data[frame]
            }
        } else {
            val data = list.mBuffers[0].mData?.reinterpret<FloatVar>() ?: return null
            for (index in samples.indices) samples[index] = data[index]
        }
        return AppAudioFrames(samples, frames, sampleRate, channels)
    }
}

private fun initTap(tap: MTAudioProcessingTapRef?, clientInfo: COpaquePointer?, storage: CPointer<COpaquePointerVar>?) {
    storage?.pointed?.value = clientInfo
}

private fun finalizeTap(tap: MTAudioProcessingTapRef?) {
    MTAudioProcessingTapGetStorage(tap)?.asStableRef<TapContext>()?.dispose()
}

private fun prepareTap(
    tap: MTAudioProcessingTapRef?,
    maxFrames: Long,
    format: CPointer<AudioStreamBasicDescription>?,
) {
    val context: TapContext = MTAudioProcessingTapGetStorage(tap)?.asStableRef<TapContext>()?.get() ?: return
    val description: AudioStreamBasicDescription = format?.pointed ?: return
    context.sampleRate = description.mSampleRate.toInt()
    context.channelCount = description.mChannelsPerFrame.toInt()
    context.planar = description.mFormatFlags and kAudioFormatFlagIsNonInterleaved != 0u
    context.readable = description.mFormatID == kAudioFormatLinearPCM &&
        description.mFormatFlags and kAudioFormatFlagIsFloat != 0u && description.mBitsPerChannel == 32u
}

@OptIn(ToolkitInternalApi::class)
private fun processTap(
    tap: MTAudioProcessingTapRef?,
    frames: Long,
    flags: UInt,
    buffers: CPointer<AudioBufferList>?,
    framesOut: CPointer<LongVar>?,
    flagsOut: CPointer<UIntVar>?,
) {
    // The source audio is fetched into the buffers the player goes on to play, so it passes unchanged.
    val status: Int = MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flagsOut, null, framesOut)
    val context: TapContext = MTAudioProcessingTapGetStorage(tap)?.asStableRef<TapContext>()?.get() ?: return
    if (status != 0 || !context.readable || buffers == null) return
    val count: Int = framesOut?.pointed?.value?.toInt() ?: return
    if (count <= 0) return
    AppAudioBus.deliver(context, context.interleaved(buffers.pointed, count) ?: return)
}
