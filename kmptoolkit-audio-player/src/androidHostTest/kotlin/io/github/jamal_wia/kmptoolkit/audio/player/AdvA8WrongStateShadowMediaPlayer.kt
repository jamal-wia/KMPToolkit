package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 8: while [failure] is set, every transport, settings and getter call
 * throws it (the platform's "illegal state" for a player in the wrong state), after counting the call by name in [reached].
 */
@Implements(MediaPlayer::class)
class AdvA8WrongStateShadowMediaPlayer : ShadowMediaPlayer() {

    private fun reach(name: String) {
        reached.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
        failure.get()?.let { throw it }
    }

    @Implementation
    override fun start() { reach("start"); super.start() }

    @Implementation
    override fun isPlaying(): Boolean { reach("isPlaying"); return super.isPlaying() }

    @Implementation
    override fun getCurrentPosition(): Int { reach("getCurrentPosition"); return super.getCurrentPosition() }

    @Implementation
    override fun getDuration(): Int { reach("getDuration"); return super.getDuration() }

    @Implementation
    override fun seekTo(msec: Int) { reach("seekTo"); super.seekTo(msec) }

    @Implementation
    override fun setVolume(left: Float, right: Float) { reach("setVolume"); super.setVolume(left, right) }

    @Implementation
    override fun setLooping(looping: Boolean) { reach("setLooping"); super.setLooping(looping) }

    companion object {
        /** Thrown by every instrumented call while set. */
        val failure: AtomicReference<RuntimeException?> = AtomicReference(null)

        /** How often each instrumented call was reached, by name. */
        val reached: ConcurrentHashMap<String, AtomicInteger> = ConcurrentHashMap()

        fun reset() {
            failure.set(null)
            reached.clear()
        }
    }
}
