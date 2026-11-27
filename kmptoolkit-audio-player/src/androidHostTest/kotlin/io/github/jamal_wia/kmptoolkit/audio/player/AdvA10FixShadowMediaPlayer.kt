package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A strict `MediaPlayer` shadow for the unit A round 10 fix tests. It counts every `playbackParams` assignment, and
 * apart the ones made while the platform was not playing (a real `MediaPlayer` would start playing there), can refuse
 * a rate, counts starts, releases and delivered callbacks, and lets a test run code after the native `start` or inside
 * the platform `seekTo`.
 */
@Implements(MediaPlayer::class)
class AdvA10FixShadowMediaPlayer : ShadowMediaPlayer() {
    val starts: AtomicInteger = AtomicInteger()
    val releases: AtomicInteger = AtomicInteger()

    /** Every `playbackParams` assignment that reached the platform, refused ones included. */
    val rateAssignments: AtomicInteger = AtomicInteger()

    /** The assignments among [rateAssignments] made while the platform was not playing. */
    val rateAssignmentsWhileNotPlaying: AtomicInteger = AtomicInteger()
    val completion: AtomicReference<MediaPlayer.OnCompletionListener?> = AtomicReference(null)
    val info: AtomicReference<MediaPlayer.OnInfoListener?> = AtomicReference(null)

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
        rateAssignments.incrementAndGet()
        if (!super.isPlaying()) rateAssignmentsWhileNotPlaying.incrementAndGet()
        require(!refuseRates.get().contains(params.speed)) { "the device refuses ${params.speed}" }
    }

    @Implementation
    override fun start() {
        super.start()
        starts.incrementAndGet()
        afterStart.get()?.invoke()
    }

    @Implementation
    override fun seekTo(msec: Int) {
        insideSeek.get()?.invoke()
        super.seekTo(msec)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completion.set(listener)
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) info.set(listener)
        super.setOnInfoListener(listener)
    }

    companion object {
        /** Runs after the platform started, on the starting thread. */
        val afterStart: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        /** Runs inside the platform `seekTo`, before it takes effect; it may throw to refuse the seek. */
        val insideSeek: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        val refuseRates: AtomicReference<Set<Float>> = AtomicReference(emptySet())

        fun reset() {
            afterStart.set(null)
            insideSeek.set(null)
            refuseRates.set(emptySet())
        }
    }
}
