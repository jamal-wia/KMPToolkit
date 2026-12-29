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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
     * Starts [source] looping at [volume], or returns null if it cannot be played. [onReady] says it can
     * be heard, during this call or later; a failure found later is told through [onFailure], never
     * during this call.
     */
    fun open(source: RingSource, volume: Float, onReady: () -> Unit, onFailure: () -> Unit): RingPlayback?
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
    private var watchdog: Job? = null
    private var recheck: Job? = null
    private var sources: List<RingSource> = emptyList()
    private var index: Int = 0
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
        sources = sources(next.sound)
        open(0)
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

    private fun open(at: Int) {
        index = at
        val source: RingSource = sources.getOrNull(at) ?: run {
            Log.w(TAG, "No alarm sound could be played.")
            return
        }
        var opened: RingPlayback? = null
        var ready = false
        // A late answer of a player already replaced means nothing.
        fun current(): Boolean = opened != null && playback === opened
        fun giveWay() {
            if (!current()) return
            releasePlayer()
            open(at + 1)
        }
        // A tone cannot change its volume later, so it does not take the fade's first step.
        val volume: Float = if (source == RingSource.Tone) callVolume() else volume()
        opened = players.open(
            source,
            volume,
            onReady = {
                ready = true
                if (current()) watchdog?.cancel()
            },
            onFailure = ::giveWay,
        )
        if (opened == null) {
            open(at + 1)
            return
        }
        playback = opened
        // A source that neither gets ready nor fails would keep the alarm silent.
        if (!ready && source is RingSource.Media) {
            watchdog = scope.launch {
                delay(READY_TIMEOUT)
                giveWay()
            }
        }
    }

    private fun volume(): Float = faded * callVolume()

    private fun callVolume(): Float = if (inCall) IN_CALL_VOLUME else 1f

    /** Reads the audio mode again, after a sign that a call may have begun or ended. */
    private fun modeMayHaveChanged(mode: Int = manager.mode) {
        if (isCall(mode) == inCall) return
        inCall = isCall(mode)
        if (sources.getOrNull(index) == RingSource.Tone && playback != null) {
            releasePlayer()
            open(index)
        } else {
            playback?.setVolume(volume())
        }
    }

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
        releasePlayer()
    }

    private fun releasePlayer() {
        watchdog?.cancel()
        watchdog = null
        playback?.release()
        playback = null
    }

    private fun openSession() {
        inCall = isCall(manager.mode)
        if (focus == null) focus = requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode -> modeMayHaveChanged(mode) }
            val handler = Handler(Looper.getMainLooper())
            manager.addOnModeChangedListener({ handler.post(it) }, listener)
            modeListener = listener
        }
    }

    private fun releaseSession() {
        recheck?.cancel()
        recheck = null
        focus?.let { abandonFocus(it) }
        focus = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as AudioManager.OnModeChangedListener?)?.let { manager.removeOnModeChangedListener(it) }
        }
        modeListener = null
    }

    private fun isCall(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION

    /**
     * Returns the token that abandons it. A refusal changes nothing: an alarm rings without focus. A
     * call takes and returns the focus, which is how it is noticed before Android 12.
     */
    private fun requestFocus(): Any {
        val listener = AudioManager.OnAudioFocusChangeListener {
            modeMayHaveChanged()
            // The focus may move before the mode says why.
            recheck?.cancel()
            recheck = scope.launch {
                delay(MODE_RECHECK)
                modeMayHaveChanged()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes())
                .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
                .build()
            manager.requestAudioFocus(request)
            return request
        }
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
        val READY_TIMEOUT: Duration = 5.seconds
        val MODE_RECHECK: Duration = 1.seconds

        fun attributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
}

/**
 * [MediaPlayer] for files, [ToneGenerator] for the last resort. Opening a source may block on a slow
 * provider, so it happens on [io]; everything else, callbacks included, on [main].
 */
internal class AndroidRingPlayers(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    main: CoroutineDispatcher = MainLooperDispatcher(),
) : RingPlayers {

    private val context: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + main)

    override fun open(
        source: RingSource,
        volume: Float,
        onReady: () -> Unit,
        onFailure: () -> Unit,
    ): RingPlayback? = try {
        when (source) {
            is RingSource.Media -> media(source.uri, volume, onReady, onFailure)
            RingSource.Tone -> tone(volume)?.also { onReady() }
        }
    } catch (exception: Exception) {
        Log.w(TAG, "Cannot play $source.", exception)
        null
    }

    private fun media(uri: Uri, volume: Float, onReady: () -> Unit, onFailure: () -> Unit): RingPlayback {
        // Made on the main thread, so that its callbacks come there.
        val player = MediaPlayer()
        var current: Float = volume
        var released = false
        var opening = true
        player.setAudioAttributes(RingAudio.attributes())
        player.setOnErrorListener { _, _, _ ->
            if (!released) onFailure()
            true
        }
        player.setOnPreparedListener {
            if (!released) {
                try {
                    it.setVolume(current, current)
                    it.start()
                    onReady()
                } catch (exception: IllegalStateException) {
                    Log.w(TAG, "Cannot start $uri.", exception)
                    onFailure()
                }
            }
        }
        scope.launch {
            var failure: Exception? = null
            withContext(io) {
                try {
                    player.setDataSource(context, uri)
                    player.isLooping = true
                } catch (exception: Exception) {
                    failure = exception
                }
            }
            opening = false
            when {
                // Released while it was opening: only now may the player be touched again.
                released -> player.release()
                failure != null -> {
                    Log.w(TAG, "Cannot play $uri.", failure)
                    onFailure()
                }

                else -> try {
                    player.prepareAsync()
                } catch (exception: IllegalStateException) {
                    // The player may have failed since its source was set; nothing else would catch it here.
                    Log.w(TAG, "Cannot prepare $uri.", exception)
                    onFailure()
                }
            }
        }
        return object : RingPlayback {
            override fun setVolume(volume: Float) {
                current = volume
                if (!released && !opening) player.setVolume(volume, volume)
            }

            override fun release() {
                if (released) return
                released = true
                if (!opening) player.release()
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
            // A generator's volume is fixed at creation; a change of it means a new one.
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
