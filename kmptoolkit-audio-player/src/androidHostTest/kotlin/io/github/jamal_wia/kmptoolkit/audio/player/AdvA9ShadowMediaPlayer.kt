package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.media.PlaybackParams
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * A `MediaPlayer` shadow of competition unit A, round 9: reports every platform call a load makes on its handle to a
 * [trace] (name, in call order) before the call takes effect, which may throw to make that call fail; counts releases per
 * instance; and keeps every listener ever installed, so a test can deliver a callback the platform queued before the
 * listener was detached.
 */
@Implements(MediaPlayer::class)
class AdvA9ShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    /** The left volume the platform was last given. */
    val leftVolumeBits: AtomicInteger = AtomicInteger(1.0f.toRawBits())
    val prepared: CopyOnWriteArrayList<MediaPlayer.OnPreparedListener> = CopyOnWriteArrayList()
    val errors: CopyOnWriteArrayList<MediaPlayer.OnErrorListener> = CopyOnWriteArrayList()
    val infos: CopyOnWriteArrayList<MediaPlayer.OnInfoListener> = CopyOnWriteArrayList()
    val completions: CopyOnWriteArrayList<MediaPlayer.OnCompletionListener> = CopyOnWriteArrayList()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }

    /** The base shadow has no `PlaybackParams`, a real `MediaPlayer` always has them; a rate is accepted and dropped. */
    @Implementation
    fun getPlaybackParams(): PlaybackParams = PlaybackParams()

    @Implementation
    fun setPlaybackParams(params: PlaybackParams) = Unit

    @Implementation
    override fun prepareAsync() {
        traced("prepareAsync")
        super.prepareAsync()
    }

    @Implementation
    override fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        if (listener != null) prepared += listener
        traced(if (listener != null) "prepared+" else "prepared-")
        super.setOnPreparedListener(listener)
    }

    @Implementation
    override fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        if (listener != null) {
            errors += listener
            traced("error+")
        }
        super.setOnErrorListener(listener)
    }

    @Implementation
    override fun setOnInfoListener(listener: MediaPlayer.OnInfoListener?) {
        if (listener != null) {
            infos += listener
            traced("info+")
        }
        super.setOnInfoListener(listener)
    }

    @Implementation
    override fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        if (listener != null) {
            completions += listener
            traced("completion+")
        }
        super.setOnCompletionListener(listener)
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        traced("volume")
        leftVolumeBits.set(left.toRawBits())
        super.setVolume(left, right)
    }

    @Implementation
    override fun setLooping(looping: Boolean) {
        traced("looping")
        super.setLooping(looping)
    }

    private fun traced(name: String) {
        trace.get()?.invoke(name)
    }

    companion object {
        /** Called with the name of each platform call, on the calling thread, before the call. */
        val trace: AtomicReference<((String) -> Unit)?> = AtomicReference(null)

        fun reset() {
            trace.set(null)
        }
    }
}
