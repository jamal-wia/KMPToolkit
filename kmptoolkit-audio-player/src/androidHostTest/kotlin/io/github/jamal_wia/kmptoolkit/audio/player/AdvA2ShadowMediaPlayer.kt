package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 2. Differences to the round 1 shadow: it records EVERY non-null
 * listener an instance was given (so a test can fire a first-phase listener the engine has since replaced, as a callback
 * the platform had already dequeued would), it can keep `prepareAsync` from ever completing by itself (the test fires
 * the callbacks by hand and from any thread), and it offers two one-shot hooks: a call right after the engine's
 * `setOnPreparedListener(null)` that follows a successful load wait, and a throwing `setOnInfoListener(null)`.
 * It uses only the `MediaPlayerEngine(context)` constructor surface.
 */
@Implements(MediaPlayer::class)
class AdvA2ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: MutableStateFlow<Int> = MutableStateFlow(0)
    val prepareCalls: MutableStateFlow<Int> = MutableStateFlow(0)
    val preparedAll: MutableStateFlow<List<MediaPlayer.OnPreparedListener>> = MutableStateFlow(emptyList())
    val errorAll: MutableStateFlow<List<MediaPlayer.OnErrorListener>> = MutableStateFlow(emptyList())
    val completionAll: MutableStateFlow<List<MediaPlayer.OnCompletionListener>> = MutableStateFlow(emptyList())
    val infoAll: MutableStateFlow<List<MediaPlayer.OnInfoListener>> = MutableStateFlow(emptyList())
    val volumes: MutableStateFlow<List<Float>> = MutableStateFlow(emptyList())

    @Implementation(methodName = "release")
    override fun _release() {
        releases.update { it + 1 }
        super._release()
    }

    @Implementation
    override fun prepareAsync() {
        prepareCalls.update { it + 1 }
        // The platform's own answer for a released player (native code throws IllegalStateException).
        if (releases.value > 0) throw IllegalStateException("prepareAsync called on a released MediaPlayer")
        if (manualPrepare.value) return
        super.prepareAsync()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) preparedAll.update { it + listener } else afterPreparedDetach.getAndUpdate { null }?.run()
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) errorAll.update { it + listener }
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) completionAll.update { it + listener }
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) {
            infoAll.update { it + listener }
        } else {
            infoDetachFailure.value?.let { throw it }
        }
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        volumes.update { it + left }
        super.setVolume(left, right)
    }

    companion object {
        /** While `true`, `prepareAsync` records the call and does nothing else: no prepared callback ever comes by itself. */
        val manualPrepare: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Runs once, inside the first `setOnPreparedListener(null)` of any instance (the one a load makes after its wait). */
        val afterPreparedDetach: MutableStateFlow<Runnable?> = MutableStateFlow(null)

        /** When set, `setOnInfoListener(null)` of every instance throws it. */
        val infoDetachFailure: MutableStateFlow<RuntimeException?> = MutableStateFlow(null)

        fun reset() {
            manualPrepare.value = false
            afterPreparedDetach.value = null
            infoDetachFailure.value = null
        }
    }
}
