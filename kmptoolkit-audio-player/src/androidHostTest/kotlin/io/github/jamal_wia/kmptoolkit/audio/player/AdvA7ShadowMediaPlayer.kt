package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 7: counts releases and listener detaches per instance and can make the detach of the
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
        releaseHook.getAndSet(null)?.run()
        super._release()
    }

    /** The info and completion listeners most recently installed (non-null) on this instance. */
    val infoListener: AtomicReference<MediaPlayer.OnInfoListener?> = AtomicReference(null)
    val completionListener: AtomicReference<MediaPlayer.OnCompletionListener?> = AtomicReference(null)

    /** How often each kind of listener was set to `null` on this instance (a detach). */
    val preparedDetaches: AtomicInteger = AtomicInteger()
    val completionDetaches: AtomicInteger = AtomicInteger()
    val infoDetaches: AtomicInteger = AtomicInteger()
    val errorDetaches: AtomicInteger = AtomicInteger()

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener == null) {
            preparedDetaches.incrementAndGet()
            detachFailure.get()?.let { throw it }
        }
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener == null) completionDetaches.incrementAndGet() else completionListener.set(listener)
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener == null) infoDetaches.incrementAndGet() else infoListener.set(listener)
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) errorListener.set(listener) else errorDetaches.incrementAndGet()
        super.setOnErrorListener(listener)
    }

    companion object {
        /** Thrown by every `setOnPreparedListener(null)` while set. */
        val detachFailure: AtomicReference<Throwable?> = AtomicReference(null)

        /** Runs once, inside the first `release` of any instance (after it was counted), before the platform frees. */
        val releaseHook: AtomicReference<Runnable?> = AtomicReference(null)

        fun reset() {
            detachFailure.set(null)
            releaseHook.set(null)
        }
    }
}
