@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * The one place in the process that asks for the audio focus for the suite. Android treats two requests of one
 * application as two clients: the second one takes the focus from the first, so a recording would pause the player
 * of its own app. All claims of the suite therefore share one platform request, with the strongest gain among them.
 *
 * Obtained from [sharedAudioFocusOwner]. Safe to call from any thread.
 */
@ToolkitInternalApi
public interface AudioFocusOwner {
    /**
     * Asks for the focus of [claim] and keeps it until the returned hold is released. [onChange] receives the
     * `AudioManager.AUDIOFOCUS_*` changes of the shared request on the main thread until then. A release from another
     * thread may cross one change that is already being delivered.
     *
     * @return `null` when the platform refuses.
     */
    public fun acquire(claim: AudioFocusClaim, onChange: (change: Int) -> Unit): AudioFocusHold?
}

/**
 * What one holder asks for.
 *
 * @param gain an `AudioManager.AUDIOFOCUS_GAIN*` constant.
 * @param usage an `AudioAttributes.USAGE_*` constant.
 * @param contentType an `AudioAttributes.CONTENT_TYPE_*` constant.
 * @param stream the `AudioManager.STREAM_*` used below API 26.
 */
@ToolkitInternalApi
public class AudioFocusClaim(
    public val gain: Int,
    public val usage: Int,
    public val contentType: Int,
    public val stream: Int,
)

/** One claim on the audio focus. */
@ToolkitInternalApi
public interface AudioFocusHold {
    /** Gives the claim back; idempotent. The last release abandons the focus. */
    public fun release()
}

/** The process-wide [AudioFocusOwner]; only the application context of [context] is kept. */
@ToolkitInternalApi
public fun sharedAudioFocusOwner(context: Context): AudioFocusOwner = SharedOwners.focus(context)

/** A separate owner, for a test that must not share the holds of the process. */
@ToolkitInternalApi
public fun createAudioFocusOwner(context: Context): AudioFocusOwner = DefaultAudioFocusOwner(
    context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager,
)

internal class DefaultAudioFocusOwner(private val audioManager: AudioManager) : AudioFocusOwner {

    private val lock: StateMachineLock = StateMachineLock()

    // All guarded by [lock]: the platform call and the bookkeeping of one transition must not interleave with another.
    private val holds: MutableList<Hold> = mutableListOf()
    private var requested: AudioFocusClaim? = null

    /** The request made last, kept to abandon it; an `AudioFocusRequest` from API 26, `null` below. */
    private var platformRequest: Any? = null

    /** Somebody else has the focus, for a moment or for good: a release does not ask for it again meanwhile. */
    private var lost: Boolean = false

    // One listener for the life of the owner: the platform tells clients apart by it.
    private val listener: AudioManager.OnAudioFocusChangeListener =
        AudioManager.OnAudioFocusChangeListener { change -> onPlatformChange(change) }

    override fun acquire(claim: AudioFocusClaim, onChange: (change: Int) -> Unit): AudioFocusHold? = lock.exclusive {
        val hold = Hold(claim, onChange)
        // Asked again also when nothing changes: after a loss this is what brings the focus back.
        if (!ask(strongest(holds + hold))) return@exclusive null
        holds.add(hold)
        hold
    }

    private fun release(hold: Hold): Unit = lock.exclusive {
        if (!holds.remove(hold)) return@exclusive
        val current: AudioFocusClaim = requested ?: return@exclusive
        if (holds.isEmpty()) {
            abandon()
            return@exclusive
        }
        val wanted: AudioFocusClaim = strongest(holds)
        if (wanted.gain != current.gain && !lost) ask(wanted)
    }

    private fun onPlatformChange(change: Int) {
        val told: List<Hold> = lock.exclusive {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> lost = true
                AudioManager.AUDIOFOCUS_GAIN -> lost = false
            }
            holds.toList()
        }
        // Outside the lock: a holder may release from here, itself or another one, which is then not told.
        told.forEach { hold -> if (lock.exclusive { hold in holds }) hold.onChange(change) }
    }

    /** The claim of the strongest gain; among equals the newest. */
    private fun strongest(among: List<Hold>): AudioFocusClaim =
        among.asReversed().minBy { rank(it.claim.gain) }.claim

    private fun rank(gain: Int): Int = when (gain) {
        AudioManager.AUDIOFOCUS_GAIN -> 0
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> 1
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> 2
        else -> 3
    }

    private fun ask(claim: AudioFocusClaim): Boolean {
        val answer: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            askSince26(claim)
        } else {
            @Suppress("DEPRECATION") // AudioFocusRequest does not exist below API 26.
            audioManager.requestAudioFocus(listener, claim.stream, claim.gain)
        }
        if (answer != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        requested = claim
        lost = false
        return true
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun askSince26(claim: AudioFocusClaim): Int {
        val request: AudioFocusRequest = AudioFocusRequest.Builder(claim.gain)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(claim.usage).setContentType(claim.contentType).build(),
            )
            .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
            .build()
        val answer: Int = audioManager.requestAudioFocus(request)
        if (answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) platformRequest = request
        return answer
    }

    private fun abandon() {
        val request: Any? = platformRequest
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request is AudioFocusRequest) {
            audioManager.abandonAudioFocusRequest(request)
        } else {
            @Suppress("DEPRECATION") // The counterpart of the request below API 26.
            audioManager.abandonAudioFocus(listener)
        }
        requested = null
        platformRequest = null
        lost = false
    }

    private inner class Hold(val claim: AudioFocusClaim, val onChange: (Int) -> Unit) : AudioFocusHold {
        override fun release() {
            release(this)
        }
    }
}
