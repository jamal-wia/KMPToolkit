package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.newEngine
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.offLooper
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runSuspending
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Breaker review of sync-5, round 1 (ticket 7.0.0): the Media3 engine's `listener` moved from a `@Volatile` field to a
 * `MutableStateFlow` cell. The SPI contract of [VideoPlaybackEngine.setListener] is "Installs the event sink, replacing any
 * previous one". A volatile field replaced the instance on every write; a cell keeps the old instance when the new one is
 * `equals` to it (decision D-9, the same trap the recorder engines had). These tests pin the volatile behaviour.
 */
@RunWith(AndroidJUnit4::class)
class Media3Sync5BreakerR1Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Remote("https://example.test/x.mp4")
    private val engine: Media3VideoEngine = newEngine(context)

    @After
    fun tearDown() {
        engine.release()
        engine.dispose()
        ShadowLooper.idleMainLooper()
    }

    /** Equal to every other [EqualListener] with the same [key], yet records into its own list: a value-equal sink. */
    private class EqualListener(private val key: String) : VideoPlaybackEngineListener {
        val failures: MutableList<Throwable> = mutableListOf()
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) {
            failures += cause
        }
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
        override fun equals(other: Any?): Boolean = other is EqualListener && other.key == key
        override fun hashCode(): Int = key.hashCode()
    }

    private fun platformListener(): Player.Listener {
        val field = Media3VideoEngine::class.java.getDeclaredField("playerListener")
        field.isAccessible = true
        return field.get(engine) as Player.Listener
    }

    @Test
    fun `a value equal listener installed second replaces the first and alone hears the next event`() {
        val first = EqualListener("sink")
        val second = EqualListener("sink")
        engine.setListener(first)
        engine.setListener(second)
        runSuspending { engine.load(source) }.getOrThrow()
        val error = PlaybackException("mid playback", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        platformListener().onPlayerError(error)
        assertEquals(emptyList(), first.failures, "the replaced listener must hear nothing (volatile semantics: the last instance written is installed)")
        assertEquals(1, second.failures.size, "the listener installed last must hear the failure")
        assertSame(error, second.failures.single())
    }

    @Test
    fun `a value equal listener installed from another thread replaces the first`() {
        val first = EqualListener("sink")
        val second = EqualListener("sink")
        engine.setListener(first)
        offLooper { engine.setListener(second) }
        runSuspending { engine.load(source) }.getOrThrow()
        platformListener().onPlayerError(PlaybackException("off thread", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertEquals(emptyList(), first.failures, "the replaced listener must hear nothing")
        assertEquals(1, second.failures.size, "the listener installed last, off the looper, must hear the failure")
    }

    @Test
    fun `the same instance detached and installed again hears the event once`() {
        val only = EqualListener("sink")
        engine.setListener(only)
        engine.setListener(null)
        engine.setListener(only)
        engine.setListener(only)
        runSuspending { engine.load(source) }.getOrThrow()
        platformListener().onPlayerError(PlaybackException("again", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertEquals(1, only.failures.size, "one failure for the one installed listener")
    }

    @Test
    fun `a listener detached before the event hears nothing even if an equal one was installed earlier`() {
        val first = EqualListener("sink")
        engine.setListener(first)
        engine.setListener(EqualListener("sink"))
        engine.setListener(null)
        runSuspending { engine.load(source) }.getOrThrow()
        platformListener().onPlayerError(PlaybackException("detached", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(first.failures.isEmpty(), "null detaches whatever was installed")
    }

    @Test
    fun `dispose twice from two threads releases the player once and leaves no player for a surface`() {
        runSuspending { engine.load(source) }.getOrThrow()
        offLooper { engine.dispose() }
        engine.dispose()
        ShadowLooper.idleMainLooper()
        assertEquals(null, engine.playerForSurface(), "a disposed engine hands out no player")
    }
}
