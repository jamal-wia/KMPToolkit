package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 8: reports every platform call a load makes on its handle to a
 * [trace] (name, in call order) before the call takes effect, counts releases, listener installs after the handle was
 * released and `prepareAsync` calls on a released handle. A real platform throws `IllegalStateException` for the latter.
 */
@Implements(MediaPlayer::class)
class AdvA8SweepShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()
    val prepareAfterRelease: AtomicInteger = AtomicInteger()
    private val released: AtomicBoolean = AtomicBoolean(false)

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        released.set(true)
        releasedLatch.get()?.countDown()
        super._release()
    }

    @Implementation
    override fun prepareAsync() {
        trace.get()?.invoke("prepareAsync")
        if (released.get()) {
            prepareAfterRelease.incrementAndGet()
            throw IllegalStateException("prepareAsync called on a released MediaPlayer")
        }
        super.prepareAsync()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) trace.get()?.invoke("prepared+") else trace.get()?.invoke("prepared-")
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) trace.get()?.invoke("error+")
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) trace.get()?.invoke("info+")
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) trace.get()?.invoke("completion+")
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        trace.get()?.invoke("volume")
        super.setVolume(left, right)
    }

    @Implementation
    override fun setLooping(looping: Boolean) {
        trace.get()?.invoke("looping")
        super.setLooping(looping)
    }

    companion object {
        /** Called with the name of each platform call a load makes, on the calling thread, before the call. */
        val trace: AtomicReference<((String) -> Unit)?> = AtomicReference(null)

        /** Counted down by the first `release` of any instance after it was set. */
        val releasedLatch: AtomicReference<java.util.concurrent.CountDownLatch?> = AtomicReference(null)

        fun reset() {
            releasedLatch.set(null)
            trace.set(null)
        }
    }
}
