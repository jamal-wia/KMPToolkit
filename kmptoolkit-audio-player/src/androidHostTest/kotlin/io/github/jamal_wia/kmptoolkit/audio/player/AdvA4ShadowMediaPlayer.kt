package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 4 (resource starvation). It counts releases per instance, and its
 * constructor can be made to fail the way the platform's does when the device has no native player handle left.
 */
@Implements(MediaPlayer::class)
class AdvA4ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    @Implementation
    override fun __constructor__() {
        constructorAttempts.incrementAndGet()
        constructorFailure.get()?.let { throw it }
        super.__constructor__()
    }

    @Implementation
    override fun prepareAsync() {
        if (manualPrepare.get()) return
        super.prepareAsync()
    }

    companion object {
        /** While `true`, `prepareAsync` does nothing: no prepared callback comes by itself. */
        val manualPrepare: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)

        /** When set, every `MediaPlayer()` throws it instead of constructing. */
        val constructorFailure: AtomicReference<Throwable?> = AtomicReference(null)

        /** How many times a `MediaPlayer()` constructor was entered, failed or not. */
        val constructorAttempts: AtomicInteger = AtomicInteger()

        fun reset() {
            constructorFailure.set(null)
            constructorAttempts.set(0)
            manualPrepare.set(false)
        }
    }
}
