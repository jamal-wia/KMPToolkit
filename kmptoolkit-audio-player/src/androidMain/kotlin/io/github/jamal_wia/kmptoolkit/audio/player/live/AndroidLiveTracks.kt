@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioModeHold
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioModeOwner

/** The engine over the real platform. Only the application context is kept. */
internal fun androidLiveEngine(context: Context): AudioTrackLiveEngine {
    val application: Context = context.applicationContext
    return AudioTrackLiveEngine(
        tracks = AndroidLiveTracks,
        loops = ThreadRenderLoops,
        communicationMode = {
            val hold: AudioModeHold =
                sharedAudioModeOwner(application).acquire(AudioManager.MODE_IN_COMMUNICATION)
            AutoCloseable { hold.release() }
        },
        audioFocus = AndroidLiveFocus(application),
    )
}

/**
 * The audio focus of the system. From API 26 the system ducks media by itself and says nothing; it asks the app to
 * where it does not, as for speech or below API 26.
 */
internal class AndroidLiveFocus(context: Context) : LiveFocus {
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun request(usage: LivePlaybackUsage, listener: (FocusChange) -> Unit): AutoCloseable? {
        val platform = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> listener(FocusChange.LOST_FOR_GOOD)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> listener(FocusChange.LOST)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> listener(FocusChange.DUCK)
                AudioManager.AUDIOFOCUS_GAIN -> listener(FocusChange.REGAINED)
            }
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requestSince26(usage, platform)
        } else {
            requestBefore26(usage, platform)
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun requestSince26(
        usage: LivePlaybackUsage,
        listener: AudioManager.OnAudioFocusChangeListener,
    ): AutoCloseable? {
        val request: AudioFocusRequest = AudioFocusRequest.Builder(focusGain(usage))
            .setAudioAttributes(liveAttributes(usage))
            .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
            .build()
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return AutoCloseable { audioManager.abandonAudioFocusRequest(request) }
    }

    @Suppress("DEPRECATION") // AudioFocusRequest does not exist below API 26.
    private fun requestBefore26(
        usage: LivePlaybackUsage,
        listener: AudioManager.OnAudioFocusChangeListener,
    ): AutoCloseable? {
        val stream: Int = when (usage) {
            LivePlaybackUsage.MEDIA -> AudioManager.STREAM_MUSIC
            LivePlaybackUsage.VOICE_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
        }
        val answer: Int = audioManager.requestAudioFocus(listener, stream, focusGain(usage))
        if (answer != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return AutoCloseable { audioManager.abandonAudioFocus(listener) }
    }
}

/**
 * A conversation is passing: the music under it pauses and comes back. A permanent gain would stop a music app for
 * good.
 */
private fun focusGain(usage: LivePlaybackUsage): Int = when (usage) {
    LivePlaybackUsage.MEDIA -> AudioManager.AUDIOFOCUS_GAIN
    LivePlaybackUsage.VOICE_COMMUNICATION -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
}

private object AndroidLiveTracks : LiveTrackFactory {
    override fun create(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveTrack? {
        val track: AudioTrack = try {
            val audioFormat: AudioFormat.Builder = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(format.sampleRate)
            when (format.channelCount) {
                1 -> audioFormat.setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                2 -> audioFormat.setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                else -> audioFormat.setChannelIndexMask((1 shl format.channelCount) - 1)
            }
            val mask: Int = if (format.channelCount == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            val minimum: Int = AudioTrack.getMinBufferSize(format.sampleRate, mask, AudioFormat.ENCODING_PCM_FLOAT)
            if (minimum <= 0) return null
            AudioTrack.Builder()
                .setAudioAttributes(liveAttributes(usage))
                .setAudioFormat(audioFormat.build())
                .setBufferSizeInBytes(minimum * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (@Suppress("SwallowedException") refused: IllegalArgumentException) {
            return null
        } catch (@Suppress("SwallowedException") refused: UnsupportedOperationException) {
            return null
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        track.setVolume(volume)
        return AndroidLiveTrack(track)
    }
}

private fun liveAttributes(usage: LivePlaybackUsage): AudioAttributes {
    val builder: AudioAttributes.Builder = AudioAttributes.Builder()
    when (usage) {
        LivePlaybackUsage.MEDIA -> builder
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        LivePlaybackUsage.VOICE_COMMUNICATION -> builder
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    }
    return builder.build()
}

private class AndroidLiveTrack(private val track: AudioTrack) : LiveTrack {
    private var listener: AudioRouting.OnRoutingChangedListener? = null

    override fun play() = track.play()

    override fun pause() = track.pause()

    override fun flush() = track.flush()

    override fun setVolume(volume: Float) {
        track.setVolume(volume)
    }

    override fun write(samples: FloatArray, offset: Int, size: Int): Int =
        track.write(samples, offset, size, AudioTrack.WRITE_BLOCKING)

    override val playbackHeadFrames: Int get() = track.playbackHeadPosition

    override val route: LiveOutputRoute?
        get() = track.routedDevice?.let { routeOf(it.type) }

    override fun setRoutingListener(listener: (() -> Unit)?) {
        this.listener?.let { track.removeOnRoutingChangedListener(it) }
        this.listener = null
        if (listener == null) return
        val added = AudioRouting.OnRoutingChangedListener { listener() }
        track.addOnRoutingChangedListener(added, Handler(Looper.getMainLooper()))
        this.listener = added
    }

    override fun release() = track.release()
}

internal fun routeOf(type: Int): LiveOutputRoute = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> LiveOutputRoute.SPEAKER
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> LiveOutputRoute.EARPIECE
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> LiveOutputRoute.WIRED
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY ->
        LiveOutputRoute.USB
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
    -> LiveOutputRoute.BLUETOOTH
    else -> LiveOutputRoute.OTHER
}
