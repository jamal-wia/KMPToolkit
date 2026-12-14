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
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock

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

    // Guards [track] against a release while a write is in it; both calls return at once.
    private val lock: StateMachineLock = StateMachineLock()
    private var track: MonitorTrack? = null
    private var observed: AutoCloseable? = null
    private var gain: Float = 1f
    private var channels: Int = 1
    private var scratch: FloatArray = FloatArray(0)

    override fun support(monitoring: Monitoring, format: PcmFormat): Support =
        if (monitoring.requireHeadphones && !headphones()) {
            Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        } else {
            Support.Supported
        }

    override fun start(monitoring: Monitoring, format: PcmFormat): Support {
        stop()
        val answer: Support = support(monitoring, format)
        if (answer != Support.Supported) return answer
        val created: MonitorTrack = tracks.create(format)
            ?: return Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        lock.exclusive {
            track = created
            gain = monitoring.gain
            channels = format.channelCount
        }
        if (monitoring.requireHeadphones) {
            val observing: AutoCloseable = devices.observe { if (!headphones()) stop() }
            lock.exclusive { observed = observing }
        }
        return Support.Supported
    }

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        lock.exclusive {
            val playing: MonitorTrack = track ?: return@exclusive
            val size: Int = frames * channels
            if (scratch.size < size) scratch = FloatArray(size)
            for (i in 0 until size) scratch[i] = (samples[offset + i] * gain).coerceIn(-1f, 1f)
            playing.write(scratch, size)
        }
    }

    override fun stop() {
        val observing: AutoCloseable? = lock.exclusive {
            track?.release()
            track = null
            observed.also { observed = null }
        }
        observing?.close()
    }

    private fun headphones(): Boolean = devices.outputs().any { it.type in HEADPHONE_TYPES }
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
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
                )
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
