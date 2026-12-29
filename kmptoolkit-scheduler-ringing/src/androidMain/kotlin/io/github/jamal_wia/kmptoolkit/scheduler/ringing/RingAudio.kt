package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One thing that can be heard. */
internal sealed interface RingSource {
    data class Media(val uri: Uri) : RingSource

    /** Needs no file: the last resort. */
    data object Tone : RingSource
}

internal interface RingPlayback {
    fun setVolume(volume: Float)

    fun release()
}

internal fun interface RingPlayers {
    /**
     * Starts [source] looping at [volume], or returns null if it cannot be played. A failure found
     * later is told through [onFailure], never during this call.
     */
    fun open(source: RingSource, volume: Float, onFailure: () -> Unit): RingPlayback?
}

/**
 * The one sound of the ringing alarms. Every call, and [scope], must be on one thread.
 *
 * It plays as alarm audio at the user's alarm volume, which it never changes, asks for audio focus and
 * rings without it, is quieter during a call and releases its player on every way out.
 */
internal class RingAudio(
    context: Context,
    private val players: RingPlayers,
    private val scope: CoroutineScope,
) {

    private data class Playing(val id: String, val sound: RingSound, val fadeIn: Duration)

    private val context: Context = context.applicationContext
    private val manager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var playing: Playing? = null
    private var playback: RingPlayback? = null
    private var fade: Job? = null
    private var faded: Float = 1f
    private var focus: Any? = null
    private var modeListener: Any? = null
    private var inCall: Boolean = false

    /** Makes [ring] the one heard, or falls silent for null. The same sound of the same alarm keeps playing. */
    fun play(ring: Ring?) {
        val next: Playing? = ring?.let { Playing(it.id, it.options.sound, it.options.fadeIn) }
        if (next == playing) return
        releasePlayback()
        playing = next
        if (next == null || next.sound == RingSound.Silent) {
            releaseSession()
            return
        }
        openSession()
        startFade(next.fadeIn)
        open(sources(next.sound), 0)
    }

    fun release() {
        play(null)
    }

    private fun sources(sound: RingSound): List<RingSource> = buildList {
        if (sound is RingSound.FromUri) add(RingSource.Media(sound.uri))
        for (type: Int in intArrayOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE)) {
            RingtoneManager.getDefaultUri(type)?.let { add(RingSource.Media(it)) }
        }
        add(RingSource.Tone)
    }.distinct()

    private fun open(sources: List<RingSource>, index: Int) {
        val source: RingSource = sources.getOrNull(index) ?: run {
            Log.w(TAG, "No alarm sound could be played.")
            return
        }
        var opened: RingPlayback? = null
        opened = players.open(source, volume()) {
            // A late failure of a player already replaced means nothing.
            if (opened != null && playback === opened) {
                playback = null
                opened?.release()
                open(sources, index + 1)
            }
        }
        if (opened == null) open(sources, index + 1) else playback = opened
    }

    private fun volume(): Float = faded * if (inCall) IN_CALL_VOLUME else 1f

    private fun startFade(duration: Duration) {
        if (duration == Duration.ZERO) {
            faded = 1f
            return
        }
        faded = 1f / FADE_STEPS
        fade = scope.launch {
            for (step: Int in 2..FADE_STEPS) {
                delay(duration / FADE_STEPS)
                faded = step.toFloat() / FADE_STEPS
                playback?.setVolume(volume())
            }
        }
    }

    private fun releasePlayback() {
        fade?.cancel()
        fade = null
        playback?.release()
        playback = null
    }

    private fun openSession() {
        inCall = isCall(manager.mode)
        if (focus == null) focus = requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                inCall = isCall(mode)
                playback?.setVolume(volume())
            }
            val handler = Handler(Looper.getMainLooper())
            manager.addOnModeChangedListener({ handler.post(it) }, listener)
            modeListener = listener
        }
    }

    private fun releaseSession() {
        focus?.let { abandonFocus(it) }
        focus = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as AudioManager.OnModeChangedListener?)?.let { manager.removeOnModeChangedListener(it) }
        }
        modeListener = null
    }

    private fun isCall(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION

    /** Returns the token that abandons it. A refusal changes nothing: an alarm rings without focus. */
    private fun requestFocus(): Any {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes())
                .build()
            manager.requestAudioFocus(request)
            return request
        }
        val listener = AudioManager.OnAudioFocusChangeListener { }
        @Suppress("DEPRECATION")
        manager.requestAudioFocus(listener, AudioManager.STREAM_ALARM, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        return listener
    }

    private fun abandonFocus(token: Any) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.abandonAudioFocusRequest(token as AudioFocusRequest)
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(token as AudioManager.OnAudioFocusChangeListener)
        }
    }

    companion object {
        private const val TAG: String = "KMPToolkitRinging"
        private const val FADE_STEPS: Int = 20
        const val IN_CALL_VOLUME: Float = 0.2f

        fun attributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
}

/** [MediaPlayer] for files, [ToneGenerator] for the last resort. */
internal class AndroidRingPlayers(context: Context) : RingPlayers {

    private val context: Context = context.applicationContext

    override fun open(source: RingSource, volume: Float, onFailure: () -> Unit): RingPlayback? = try {
        when (source) {
            is RingSource.Media -> media(source.uri, volume, onFailure)
            RingSource.Tone -> tone(volume)
        }
    } catch (exception: Exception) {
        Log.w(TAG, "Cannot play $source.", exception)
        null
    }

    private fun media(uri: Uri, volume: Float, onFailure: () -> Unit): RingPlayback {
        val player = MediaPlayer()
        var current: Float = volume
        var released = false
        try {
            player.setAudioAttributes(RingAudio.attributes())
            player.setDataSource(context, uri)
            player.isLooping = true
            player.setOnErrorListener { _, _, _ ->
                onFailure()
                true
            }
            player.setOnPreparedListener {
                if (!released) {
                    it.setVolume(current, current)
                    it.start()
                }
            }
            // Not prepare(): an app's uri may be slow, and this runs on the main thread.
            player.prepareAsync()
        } catch (exception: Exception) {
            player.release()
            throw exception
        }
        return object : RingPlayback {
            override fun setVolume(volume: Float) {
                current = volume
                if (!released) player.setVolume(volume, volume)
            }

            override fun release() {
                released = true
                player.release()
            }
        }
    }

    private fun tone(volume: Float): RingPlayback? {
        val generator = ToneGenerator(AudioManager.STREAM_ALARM, (volume * ToneGenerator.MAX_VOLUME).toInt())
        if (!generator.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK)) {
            generator.release()
            return null
        }
        return object : RingPlayback {
            // A generator's volume is fixed at creation; the last resort does not fade.
            override fun setVolume(volume: Float) = Unit

            override fun release() {
                generator.stopTone()
                generator.release()
            }
        }
    }

    private companion object {
        const val TAG: String = "KMPToolkitRinging"
    }
}
