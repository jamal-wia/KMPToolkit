package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 10. It keeps the rate the platform was last given, counts
 * releases and starts per instance, reports `start`, `seekTo` and `isPlaying` to a [trace] before the call takes
 * effect (which may throw to make the call fail), and can model the platform's native end: playback stops at once,
 * the completion callback is delivered later on the main looper.
 */
@Implements(MediaPlayer::class)
class AdvA10ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()
    val starts: AtomicInteger = AtomicInteger()

    /** The rate the platform was last given. */
    val rateBits: AtomicInteger = AtomicInteger(1.0f.toRawBits())
    val completion: AtomicReference<MediaPlayer.OnCompletionListener?> = AtomicReference(null)

    val seekComplete: AtomicReference<MediaPlayer.OnSeekCompleteListener?> = AtomicReference(null)

    val rate: Float get() = Float.fromBits(rateBits.get())

    /** Whether the platform is playing, read without going through the [trace]. */
    val playingNow: Boolean get() = super.isPlaying()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    fun getPlaybackParams(): PlaybackParams = PlaybackParams()

    @Implementation
    fun setPlaybackParams(params: PlaybackParams) {
        rateBits.set(params.speed.toRawBits())
    }

    @Implementation
    override fun start() {
        traced("start")
        starts.incrementAndGet()
        super.start()
    }

    @Implementation
    override fun seekTo(msec: Int) {
        traced("seekTo")
        super.seekTo(msec)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completion.set(listener)
        current.set(listener)
        // The scheduled end of the shadow calls its listener field without a null check, and the engine clears that
        // field on another thread while it does: a platform ignores an end that nobody listens to, so the shadow always
        // holds a listener that forwards to the one the engine set last (or to none).
        super.setOnCompletionListener(forwarder)
    }

    private val current: AtomicReference<MediaPlayer.OnCompletionListener?> = AtomicReference(null)
    private val forwarder: MediaPlayer.OnCompletionListener =
        MediaPlayer.OnCompletionListener { player: MediaPlayer -> current.get()?.onCompletion(player) }

    @Implementation
    override fun setOnSeekCompleteListener(listener: MediaPlayer.OnSeekCompleteListener?) {
        if (listener != null) seekComplete.set(listener)
        super.setOnSeekCompleteListener(listener)
    }

    private fun traced(name: String) {
        trace.get()?.invoke(name)
    }

    companion object {
        /** Called with the name of a platform call, on the calling thread, before the call. */
        val trace: AtomicReference<((String) -> Unit)?> = AtomicReference(null)

        fun reset() {
            trace.set(null)
        }
    }
}
