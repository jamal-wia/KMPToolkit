@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** One output stream for monitoring. */
internal interface MonitorTrack {
    /** Queues what fits without blocking; the rest is dropped. */
    fun write(samples: FloatArray, size: Int)

    fun release()
}

internal fun interface MonitorTracks {
    /** Null when the platform cannot build a playing track in [format]. */
    fun create(format: PcmFormat): MonitorTrack?
}

private val HEADPHONE_TYPES: Set<Int> = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

/**
 * Hearing yourself through an `AudioTrack` fed by the recorder. With [Monitoring.requireHeadphones] it needs a wired,
 * USB or Bluetooth output and stops when the last one goes, so that the speaker is never fed back into the microphone.
 */
internal class AndroidMonitor(
    private val tracks: MonitorTracks,
    private val devices: DeviceCatalog,
) : MonitorPort {

    // The delivery thread only reads this cell, so a release never makes it wait. One write may still go into a track
    // that is being released, which the platform answers with an error nobody needs.
    private val playing: MutableStateFlow<Playing?> = MutableStateFlow(null)

    // Used by the delivery thread alone.
    private var scratch: FloatArray = FloatArray(0)

    override fun support(monitoring: Monitoring, format: PcmFormat): Support = when {
        // The monitoring track is mono or stereo.
        format.channelCount > 2 -> Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        monitoring.requireHeadphones && !headphones() ->
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        else -> Support.Supported
    }

    override fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit): Support {
        stop()
        val answer: Support = support(monitoring, format)
        if (answer != Support.Supported) return answer
        val created: MonitorTrack = tracks.create(format)
            ?: return Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        val opened = Playing(created, monitoring.gain, format.channelCount)
        playing.value = opened
        if (monitoring.requireHeadphones) {
            opened.observation.value = devices.observe {
                if (!headphones() && playing.compareAndSet(opened, null)) {
                    opened.release()
                    onLost()
                }
            }
            // The last headphone may have gone while the observation was being set up.
            if (playing.value !== opened) opened.stopObserving()
        }
        return Support.Supported
    }

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        val current: Playing = playing.value ?: return
        val size: Int = frames * current.channels
        if (scratch.size < size) scratch = FloatArray(size)
        for (i in 0 until size) scratch[i] = (samples[offset + i] * current.gain).coerceIn(-1f, 1f)
        current.track.write(scratch, size)
    }

    override fun stop() {
        playing.getAndUpdate { null }?.release()
    }

    private fun headphones(): Boolean = devices.outputs().any { it.type in HEADPHONE_TYPES }

    private class Playing(val track: MonitorTrack, val gain: Float, val channels: Int) {
        val observation: MutableStateFlow<AutoCloseable?> = MutableStateFlow(null)

        fun stopObserving() {
            observation.getAndUpdate { null }?.close()
        }

        fun release() {
            track.release()
            stopObserving()
        }
    }
}

/**
 * The attributes of the monitor track. From API 29 no capture may take it: the app's own playback is otherwise
 * captured into a device-audio track.
 */
internal fun monitorAttributes(): AudioAttributes {
    val builder: AudioAttributes.Builder = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        builder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
    }
    return builder.build()
}

/** The real monitoring tracks: low latency from API 26, the plain mode before. */
internal object AndroidMonitorTracks : MonitorTracks {
    override fun create(format: PcmFormat): MonitorTrack? {
        val mask: Int = when (format.channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> return null
        }
        val minimum: Int = AudioTrack.getMinBufferSize(format.sampleRate, mask, AudioFormat.ENCODING_PCM_FLOAT)
        if (minimum <= 0) return null
        val track: AudioTrack = try {
            val builder: AudioTrack.Builder = AudioTrack.Builder()
                .setAudioAttributes(monitorAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(format.sampleRate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(minimum)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) lowLatency(builder)
            builder.build()
        } catch (@Suppress("SwallowedException") refused: IllegalArgumentException) {
            return null
        } catch (@Suppress("SwallowedException") refused: UnsupportedOperationException) {
            return null
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        track.play()
        return object : MonitorTrack {
            override fun write(samples: FloatArray, size: Int) {
                track.write(samples, 0, size, AudioTrack.WRITE_NON_BLOCKING)
            }

            override fun release() = track.release()
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun lowLatency(builder: AudioTrack.Builder) {
        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
    }
}
