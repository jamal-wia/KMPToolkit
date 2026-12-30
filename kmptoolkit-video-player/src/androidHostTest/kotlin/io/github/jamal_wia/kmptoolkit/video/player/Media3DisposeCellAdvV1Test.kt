package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.fakeSource
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runSuspending
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Unit V round 1, named target VM-3 (Media3 `disposed`, check-then-set kept 1:1 under D-7, ruling Q-4): "VM-3's double
 * dispose is harmless (the second posted block finds `player == null`)". Contract sentences: VideoPlaybackEngine.dispose
 * "Called exactly once ... nothing is called on the engine afterwards", release "Idempotent". The ExoPlayer is wrapped in
 * a counting proxy so a second `release()` or `removeListener` would show; the control is a proxy call made by hand.
 */
@RunWith(AndroidJUnit4::class)
class Media3DisposeCellAdvV1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Remote("https://example.test/x.mp4")

    /** Counts every call on the wrapped player by method name and forwards it. */
    private class CountingPlayer(val real: ExoPlayer) : InvocationHandler {
        val counts: MutableMap<String, AtomicInteger> = ConcurrentHashMap()

        override fun invoke(proxy: Any, method: java.lang.reflect.Method, args: Array<out Any?>?): Any? {
            counts.getOrPut(method.name) { AtomicInteger() }.incrementAndGet()
            try {
                return method.invoke(real, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        fun count(name: String): Int = counts[name]?.get() ?: 0
    }

    private class Rig(val engine: Media3VideoEngine, val counting: CountingPlayer, val proxy: ExoPlayer)

    private fun newRig(): Rig {
        var handler: CountingPlayer? = null
        var proxied: ExoPlayer? = null
        val engine = Media3VideoEngine(
            context = context,
            looper = Looper.getMainLooper(),
            playerFactory = { playerContext: Context, looper: Looper ->
                val real: ExoPlayer = TestExoPlayerBuilder(playerContext).setLooper(looper).build()
                val counting = CountingPlayer(real)
                handler = counting
                (Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java), counting) as ExoPlayer).also { proxied = it }
            },
            mediaSourceFactory = { _, _ -> fakeSource() },
        )
        runSuspending { engine.load(source) }.getOrThrow()
        return Rig(engine, checkNotNull(handler) { "the engine never built its player" }, checkNotNull(proxied))
    }

    private fun platformListener(engine: Media3VideoEngine): Player.Listener {
        val field = Media3VideoEngine::class.java.getDeclaredField("playerListener")
        field.isAccessible = true
        return field.get(engine) as Player.Listener
    }

    private class Heard : VideoPlaybackEngineListener {
        val failures: MutableList<Throwable> = CopyOnWriteArrayList()
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) { failures += cause }
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
    }

    @Test
    fun `control - a single dispose releases the player once and the counter can count two`() {
        val rig: Rig = newRig()
        rig.engine.dispose()
        ShadowLooper.idleMainLooper()
        assertEquals(1, rig.counting.count("release"), "one dispose, one release")
        rig.proxy.release() // a second release made by hand: ExoPlayer allows it, the counter must show it
        assertEquals(2, rig.counting.count("release"), "control: the counter distinguishes one release from two")
    }

    @Test
    fun `a second dispose releases nothing more and the disposed engine stays silent`() {
        val rig: Rig = newRig()
        val heard = Heard()
        rig.engine.setListener(heard)
        rig.engine.dispose()
        rig.engine.dispose()
        ShadowLooper.idleMainLooper()
        assertEquals(1, rig.counting.count("release"), "release() runs once")
        assertEquals(1, rig.counting.count("removeListener"), "removeListener runs once")
        // a listener call after the dispose: the disposed engine says nothing
        platformListener(rig.engine).onPlayerError(PlaybackException("late", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        ShadowLooper.idleMainLooper()
        assertEquals(0, heard.failures.size, "a disposed engine reported a failure")
        assertNull(rig.engine.playerForSurface(), "a disposed engine hands out no player")
        rig.engine.release()
        ShadowLooper.idleMainLooper()
        assertEquals(1, rig.counting.count("release"), "release() after dispose released again")
    }

    /** Equal to every other instance; replaces itself with its twin from inside its own callback. */
    private class SwappingListener(val name: String, val log: MutableList<String>) : VideoPlaybackEngineListener {
        var onFailure: () -> Unit = {}
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) {
            log += "$name:size=$size"
            onFailure()
        }
        override fun equals(other: Any?): Boolean = other is SwappingListener
        override fun hashCode(): Int = 0
    }

    @Test
    fun `D-9 an equal listener installed from inside a callback replaces the caller for the next event`() {
        val rig: Rig = newRig()
        val log: MutableList<String> = CopyOnWriteArrayList()
        val first = SwappingListener("first", log)
        val second = SwappingListener("second", log)
        first.onFailure = { rig.engine.setListener(second) }
        rig.engine.setListener(first)
        val listener: Player.Listener = platformListener(rig.engine)
        listener.onVideoSizeChanged(androidx.media3.common.VideoSize(32, 24))
        listener.onVideoSizeChanged(androidx.media3.common.VideoSize(40, 30))
        assertEquals(listOf("first:size=${VideoSize(32, 24)}", "second:size=${VideoSize(40, 30)}"), log.toList(), "the replaced listener hears nothing after the swap")
        rig.engine.release()
        rig.engine.dispose()
        ShadowLooper.idleMainLooper()
    }
}
