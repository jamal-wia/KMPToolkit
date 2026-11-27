package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A strict `MediaPlayer` shadow for the unit A round 10 fix tests. It counts every `playbackParams` assignment, and
 * apart the ones made while the platform was not playing (a real `MediaPlayer` would start playing there), can refuse
 * a rate or answer an assignment with a state error, counts starts and releases, keeps the last rate it took, and
 * lets a test run code before or after the native `start`, at a `playbackParams` read or inside the platform `seekTo`.
 */
@Implements(MediaPlayer::class)
class AdvA10FixShadowMediaPlayer : ShadowMediaPlayer() {
    val starts: AtomicInteger = AtomicInteger()

    /** Every `playbackParams` assignment that reached the platform, refused ones included. */
    val rateAssignments: AtomicInteger = AtomicInteger()

    /** The assignments among [rateAssignments] made while the platform was not playing. */
    val rateAssignmentsWhileNotPlaying: AtomicInteger = AtomicInteger()
    val releases: AtomicInteger = AtomicInteger()

    /** The bits of the last rate the platform accepted. */
    private val rateBits: AtomicInteger = AtomicInteger(1.0f.toRawBits())
    val rate: Float get() = Float.fromBits(rateBits.get())
    val completion: AtomicReference<MediaPlayer.OnCompletionListener?> = AtomicReference(null)

    val playingNow: Boolean get() = super.isPlaying()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    fun getPlaybackParams(): PlaybackParams {
        // Taken out before it runs: a call the hook makes reads the params too.
        atRateRead.getAndSet(null)?.invoke()
        return PlaybackParams()
    }

    @Implementation
    fun setPlaybackParams(params: PlaybackParams) {
        rateAssignments.incrementAndGet()
        if (!super.isPlaying()) rateAssignmentsWhileNotPlaying.incrementAndGet()
        check(!failRateAssignments.get()) { "the platform is in the wrong state for a rate" }
        require(!refuseRates.get().contains(params.speed)) { "the device refuses ${params.speed}" }
        rateBits.set(params.speed.toRawBits())
    }

    @Implementation
    override fun start() {
        beforeStart.getAndSet(null)?.invoke()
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

    companion object {
        /** Runs once inside `start`, before the platform starts, on the starting thread. */
        val beforeStart: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        /** Runs once at the next `playbackParams` read, on the reading thread. */
        val atRateRead: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        /** While `true` every `playbackParams` assignment throws `IllegalStateException`. */
        val failRateAssignments: AtomicBoolean = AtomicBoolean(false)

        /** Runs after the platform started, on the starting thread. */
        val afterStart: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        /** Runs inside the platform `seekTo`, before it takes effect; it may throw to refuse the seek. */
        val insideSeek: AtomicReference<(() -> Unit)?> = AtomicReference(null)

        val refuseRates: AtomicReference<Set<Float>> = AtomicReference(emptySet())

        fun reset() {
            beforeStart.set(null)
            atRateRead.set(null)
            failRateAssignments.set(false)
            afterStart.set(null)
            insideSeek.set(null)
            refuseRates.set(emptySet())
        }
    }
}
