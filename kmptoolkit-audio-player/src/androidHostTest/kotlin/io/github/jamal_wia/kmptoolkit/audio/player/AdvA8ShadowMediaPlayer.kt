package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 8: counts releases and `prepareAsync` calls per instance, answers a
 * `prepareAsync` on a released instance the way the platform does (`IllegalStateException`), and offers a one-shot hook
 * that runs inside the first non-null `setOnPreparedListener` of any instance (the first platform call a load makes after
 * it registered its wait for the preparation) and one inside the first `release`.
 */
@Implements(MediaPlayer::class)
class AdvA8ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()
    val prepareCalls: AtomicInteger = AtomicInteger()

    /** `prepareAsync` calls that arrived after this instance had been released. */
    val prepareAfterRelease: AtomicInteger = AtomicInteger()
    private val released: AtomicBoolean = AtomicBoolean(false)

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        released.set(true)
        releaseFailure.getAndSet(null)?.let { throw it }
        releaseHook.getAndSet(null)?.run()
        super._release()
    }

    @Implementation
    override fun prepareAsync() {
        prepareCalls.incrementAndGet()
        if (released.get()) {
            prepareAfterRelease.incrementAndGet()
            throw IllegalStateException("prepareAsync called on a released MediaPlayer")
        }
        super.prepareAsync()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) afterRegisteredWait.getAndSet(null)?.run()
        super.setOnPreparedListener(listener)
    }

    companion object {
        /** Runs once, inside the first non-null `setOnPreparedListener` of any instance. */
        val afterRegisteredWait: AtomicReference<Runnable?> = AtomicReference(null)

        /** Runs once, inside the first `release` of any instance, after it was counted. */
        val releaseHook: AtomicReference<Runnable?> = AtomicReference(null)

        /** Thrown once by the next `release` of any instance (the native call dying with an `Error`). */
        val releaseFailure: AtomicReference<Throwable?> = AtomicReference(null)

        fun reset() {
            releaseFailure.set(null)
            afterRegisteredWait.set(null)
            releaseHook.set(null)
        }
    }
}
