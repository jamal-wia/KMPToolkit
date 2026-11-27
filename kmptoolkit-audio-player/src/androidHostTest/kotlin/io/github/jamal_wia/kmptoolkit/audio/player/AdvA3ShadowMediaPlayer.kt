package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 3. It counts releases per instance, answers `prepareAsync` on a
 * released instance with the platform's `IllegalStateException`, can keep `prepareAsync` from completing by itself,
 * and offers one-shot hooks a test uses to park a thread INSIDE a platform call: the first `setOnPreparedListener(null)`
 * (the engine's first detach, in `release()` after it cleared its cell, or in `load` after a finished wait), and every
 * `getDuration` / `getCurrentPosition` (a native call that does not return).
 */
@Implements(MediaPlayer::class)
class AdvA3ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    /** Every completion listener this instance was given, so a test can fire one the engine has since detached. */
    val completionAll: AtomicReference<List<MediaPlayer.OnCompletionListener>> = AtomicReference(emptyList())

    /** Every info and error listener this instance was given. */
    val infoAll: AtomicReference<List<MediaPlayer.OnInfoListener>> = AtomicReference(emptyList())
    val errorAll: AtomicReference<List<MediaPlayer.OnErrorListener>> = AtomicReference(emptyList())

    /** The last volume applied to this instance, or `null` if none was. */
    val lastVolume: AtomicReference<Float?> = AtomicReference(null)

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
        releaseFailure.get()?.let { throw it }
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completionAll.updateAndGet { it + listener }
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) errorAll.updateAndGet { it + listener }
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) infoAll.updateAndGet { it + listener }
        if (listener == null) detachFailure.get()?.let { throw it }
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        lastVolume.set(left)
        super.setVolume(left, right)
    }

    @Implementation
    override fun prepareAsync() {
        if (releases.get() > 0) throw IllegalStateException("prepareAsync called on a released MediaPlayer")
        prepareFailure.get()?.let { throw it }
        prepareHook.get()?.run()
        if (manualPrepare.get()) return
        super.prepareAsync()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener == null) detachHook.getAndSet(null)?.run()
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun getDuration(): Int {
        durationHook.get()?.run()
        durationAnswer.get()?.let { return it }
        return super.getDuration()
    }

    @Implementation
    override fun getCurrentPosition(): Int {
        positionHook.get()?.run()
        positionAnswer.get()?.let { return it }
        return super.getCurrentPosition()
    }

    companion object {
        /** While `true`, `prepareAsync` does nothing: no prepared callback comes by itself. */
        val manualPrepare: AtomicBoolean = AtomicBoolean(false)

        /** Runs once, inside the first `setOnPreparedListener(null)` of any instance. */
        val detachHook: AtomicReference<Runnable?> = AtomicReference(null)

        /** Runs inside every live `prepareAsync`, before the platform starts preparing. */
        val prepareHook: AtomicReference<Runnable?> = AtomicReference(null)

        /** When set, `getDuration` answers this instead of the shadow's value. */
        val durationAnswer: AtomicReference<Int?> = AtomicReference(null)

        /** When set, `getCurrentPosition` answers this instead of the shadow's value. */
        val positionAnswer: AtomicReference<Int?> = AtomicReference(null)

        /** Runs inside every `getDuration` while set. */
        val durationHook: AtomicReference<Runnable?> = AtomicReference(null)

        /** Runs inside every `getCurrentPosition` while set. */
        val positionHook: AtomicReference<Runnable?> = AtomicReference(null)

        /** When set, `setOnInfoListener(null)` of every instance throws it. */
        val detachFailure: AtomicReference<RuntimeException?> = AtomicReference(null)

        /** When set, `prepareAsync` of every instance throws it (on a live instance). */
        val prepareFailure: AtomicReference<RuntimeException?> = AtomicReference(null)

        /** When set, `release` of every instance throws it after the instance counted and did the release. */
        val releaseFailure: AtomicReference<RuntimeException?> = AtomicReference(null)

        fun reset() {
            detachFailure.set(null)
            prepareFailure.set(null)
            releaseFailure.set(null)
            manualPrepare.set(false)
            prepareHook.set(null)
            durationAnswer.set(null)
            positionAnswer.set(null)
            detachHook.set(null)
            durationHook.set(null)
            positionHook.set(null)
        }
    }
}
