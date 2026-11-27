package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 7: counts releases per instance and can make the detach of the
 * prepared listener (`setOnPreparedListener(null)`, the first setter `release()` calls) throw any [Throwable], not
 * only a `RuntimeException`. [reset] clears the switch.
 */
@Implements(MediaPlayer::class)
class AdvA7ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    /** The error listener most recently installed (non-null) on this instance. */
    val errorListener: AtomicReference<MediaPlayer.OnErrorListener?> = AtomicReference(null)

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener == null) detachFailure.get()?.let { throw it }
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) errorListener.set(listener)
        super.setOnErrorListener(listener)
    }

    companion object {
        /** Thrown by every `setOnPreparedListener(null)` while set. */
        val detachFailure: AtomicReference<Throwable?> = AtomicReference(null)

        fun reset() {
            detachFailure.set(null)
        }
    }
}
