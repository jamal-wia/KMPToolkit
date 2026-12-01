package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 6 (hostile platform). Per instance it counts releases and
 * remembers every listener it was handed; process-wide it can park a native `release`, refuse single setters, and keep
 * `prepareAsync` from completing by itself. [reset] clears every switch.
 */
@Implements(MediaPlayer::class)
class AdvA6ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    /** The last volume this instance accepted, or `null` if none. */
    val lastVolume: AtomicReference<Float?> = AtomicReference(null)
    val preparedAll: AtomicReference<List<MediaPlayer.OnPreparedListener>> = AtomicReference(emptyList())
    val infoAll: AtomicReference<List<MediaPlayer.OnInfoListener>> = AtomicReference(emptyList())
    val completionAll: AtomicReference<List<MediaPlayer.OnCompletionListener>> = AtomicReference(emptyList())
    val errorAll: AtomicReference<List<MediaPlayer.OnErrorListener>> = AtomicReference(emptyList())
    private val infoInstalls: AtomicInteger = AtomicInteger()
    private val preparedInstalls: AtomicInteger = AtomicInteger()
    private val errorInstalls: AtomicInteger = AtomicInteger()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        releaseHook.getAndSet(null)?.run()
        super._release()
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        volumeFailure.get()?.let { throw it }
        lastVolume.set(left)
        super.setVolume(left, right)
    }

    @Implementation
    override fun setLooping(looping: Boolean) {
        loopingFailure.get()?.let { throw it }
        super.setLooping(looping)
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) {
            preparedAll.updateAndGet { it + listener }
            if (preparedInstalls.incrementAndGet() == 1) firstPreparedFailure.get()?.let { throw it }
        }
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) {
            infoAll.updateAndGet { it + listener }
            if (infoInstalls.incrementAndGet() == 1) firstInfoFailure.get()?.let { throw it }
        }
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completionAll.updateAndGet { it + listener }
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) {
            errorAll.updateAndGet { it + listener }
            if (errorInstalls.incrementAndGet() == 1) firstErrorFailure.get()?.let { throw it }
        }
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun prepareAsync() {
        prepareHook.get()?.run()
        if (manualPrepare.get()) return
        super.prepareAsync()
    }

    companion object {
        /** Runs once, inside the first `release` of any instance (after it was counted), before the platform frees. */
        val releaseHook: AtomicReference<Runnable?> = AtomicReference(null)
        val volumeFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val loopingFailure: AtomicReference<RuntimeException?> = AtomicReference(null)

        /** Thrown by the first non-null `setOnPreparedListener` / `setOnInfoListener` / `setOnErrorListener` of an instance. */
        val firstPreparedFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val firstInfoFailure: AtomicReference<RuntimeException?> = AtomicReference(null)
        val firstErrorFailure: AtomicReference<RuntimeException?> = AtomicReference(null)

        /** Runs inside every `prepareAsync`, before the platform starts preparing. */
        val prepareHook: AtomicReference<Runnable?> = AtomicReference(null)
        val manualPrepare: AtomicBoolean = AtomicBoolean(false)

        fun reset() {
            releaseHook.set(null)
            volumeFailure.set(null)
            loopingFailure.set(null)
            firstPreparedFailure.set(null)
            firstInfoFailure.set(null)
            firstErrorFailure.set(null)
            prepareHook.set(null)
            manualPrepare.set(false)
        }
    }
}
