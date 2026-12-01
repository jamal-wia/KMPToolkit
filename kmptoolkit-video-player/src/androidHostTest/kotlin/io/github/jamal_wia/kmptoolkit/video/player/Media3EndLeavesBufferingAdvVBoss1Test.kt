package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.newEngine
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runSuspending
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper

/**
 * Unit V boss 1: the end of media reached straight from `STATE_BUFFERING` (a seek onto the end while data was still
 * loading, or the last chunk arriving as the source ends). Written because the hand mutant that drops `reportBuffering(false)`
 * from the `STATE_ENDED` branch of `Media3VideoEngine` survived every `Media3*` test.
 *
 * Contract: `VideoPlaybackEngineListener.onBufferingChanged`, "Playback started or stopped waiting for data", and
 * docs/kmptoolkit-video-player/05-platform-notes.md, Events: "`STATE_BUFFERING` / leaving it | `isBufferingFlow` `true` /
 * `false`". Leaving `STATE_BUFFERING` for the end is leaving it: the listener hears the stall end, before the completion.
 *
 * The two playback states are delivered through the engine's own `Player.Listener` on the looper thread (Robolectric's main
 * thread), the way ExoPlayer delivers them; the ExoPlayer underneath has a source loaded, so `loaded` holds.
 */
@RunWith(AndroidJUnit4::class)
class Media3EndLeavesBufferingAdvVBoss1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val events: MutableList<String> = mutableListOf()
    private val engine: Media3VideoEngine = newEngine(context).also {
        it.setListener(object : VideoPlaybackEngineListener {
            override fun onCompleted() {
                events += "completed"
            }
            override fun onFailed(cause: Throwable) {
                events += "failed"
            }
            override fun onBufferingChanged(isBuffering: Boolean) {
                events += "buffering=$isBuffering"
            }
            override fun onVideoSizeChanged(size: VideoSize?) = Unit
        })
    }

    @After
    fun tearDown() {
        engine.release()
        engine.dispose()
        ShadowLooper.idleMainLooper()
    }

    private fun platformListener(): Player.Listener {
        val field = Media3VideoEngine::class.java.getDeclaredField("playerListener")
        field.isAccessible = true
        return field.get(engine) as Player.Listener
    }

    @Test
    fun `an end reached while buffering ends the stall before the completion`() {
        runSuspending { engine.load(VideoSource.Asset("clips/intro.mp4")) }.getOrThrow()
        ShadowLooper.idleMainLooper()
        events.clear()
        val platform: Player.Listener = platformListener()

        platform.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertEquals(listOf("buffering=true"), events, "control: entering STATE_BUFFERING is a stall")
        platform.onPlaybackStateChanged(Player.STATE_ENDED)

        assertEquals(listOf("buffering=true", "buffering=false", "completed"), events)
    }

    @Test
    fun `control - an end reached from ready reports only the completion`() {
        runSuspending { engine.load(VideoSource.Asset("clips/intro.mp4")) }.getOrThrow()
        ShadowLooper.idleMainLooper()
        events.clear()

        platformListener().onPlaybackStateChanged(Player.STATE_ENDED)

        assertEquals(listOf("completed"), events)
    }
}
