@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioAttributes
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturedUsage
import io.github.jamal_wia.kmptoolkit.audio.recorder.CombinedSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProjectionDeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

private const val PLAYBACK_CAPTURE_SDK: Int = 29

/** Tells when a projection ends. */
internal fun interface ProjectionPort {
    /** Calls [onStop] once the user or the system ends [projection], until closed. */
    fun observeStop(projection: MediaProjection, onStop: () -> Unit): AutoCloseable
}

/**
 * Playback capture through a `MediaProjection` the app obtained. Android captures only media, game and unknown usages
 * of apps that allow it, never voice calls, and offers no other way to read what the device plays.
 */
internal class PlaybackCaptureSource(
    private val sdk: Int,
    private val projections: ProjectionPort,
) : DeviceTrackSource {

    override fun support(sources: AudioSources): Support {
        val refusal: Unsupported? = refusal(sources)
        return if (refusal == null) Support.Supported else Support.No(refusal)
    }

    override fun open(sources: AudioSources, onStopped: () -> Unit): DeviceTrack {
        refusal(sources)?.let { throw CaptureRefusedException(RecorderError.UnsupportedSource(it)) }
        val source: ProjectionDeviceSources = checkNotNull(projectionSources(sources))
        val observed: AutoCloseable = projections.observeStop(source.projection, onStopped)
        return object : DeviceTrack {
            override val spec: PlaybackCaptureSpec = PlaybackCaptureSpec(
                projection = source.projection,
                usages = source.usages.sorted().map { usageValue(it) },
            )

            override fun close() = observed.close()
        }
    }

    private fun refusal(sources: AudioSources): Unsupported? = when {
        sdk < PLAYBACK_CAPTURE_SDK ->
            Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, PLAYBACK_CAPTURE_SDK.toString())
        // Device audio without a projection (a scope of the desktop, an iOS source) cannot be captured here.
        projectionSources(sources) == null -> Unsupported(UnsupportedCode.PLATFORM_CANNOT)
        else -> null
    }

    private fun projectionSources(sources: AudioSources): ProjectionDeviceSources? =
        ((sources as? CombinedSources)?.deviceAudio ?: sources) as? ProjectionDeviceSources

    private fun usageValue(usage: CapturedUsage): Int = when (usage) {
        CapturedUsage.MEDIA -> AudioAttributes.USAGE_MEDIA
        CapturedUsage.GAME -> AudioAttributes.USAGE_GAME
        CapturedUsage.UNKNOWN -> AudioAttributes.USAGE_UNKNOWN
    }
}

/** The callback of the real projection. */
internal object AndroidProjections : ProjectionPort {
    override fun observeStop(projection: MediaProjection, onStop: () -> Unit): AutoCloseable {
        val callback = object : MediaProjection.Callback() {
            override fun onStop() = onStop()
        }
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        return AutoCloseable { projection.unregisterCallback(callback) }
    }
}
