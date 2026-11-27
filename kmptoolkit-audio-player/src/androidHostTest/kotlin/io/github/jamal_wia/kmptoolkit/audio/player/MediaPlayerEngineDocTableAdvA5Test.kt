package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 5, contract lawyer: the table "Where the fake differs from the real Android engine" of 06-testing.md makes
 * sentences about the real engine: "`seekTo(n)` beyond the length: clamps to the length", "`start()` after completion:
 * restarts from `0`", "`start()` or `seekTo(n)` with nothing loaded: both ignored", "`durationMs()` with nothing
 * loaded ... after a failed or cancelled load, after `release()`: 0".
 */
@RunWith(AndroidJUnit4::class)
class MediaPlayerEngineDocTableAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        engine.release()
    }

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a seek beyond the length clamps to the length`() = runBlocking {
        assertNull(loadOnce())
        for (target: Long in listOf(DURATION_MS + 1L, DURATION_MS * 3L, Int.MAX_VALUE.toLong(), Long.MAX_VALUE)) {
            engine.seekTo(1_000L)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1_000L, engine.positionMs(), "control: the plain seek lands")
            engine.seekTo(target)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(DURATION_MS.toLong(), engine.positionMs(), "a seek to $target must clamp to the length")
        }
    }

    @Test
    fun `start after completion restarts from zero`() = runBlocking {
        val completions = AtomicInteger()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() { completions.incrementAndGet() }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        assertNull(loadOnce())
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        engine.start()
        assertTrue(player.isPlaying, "control: playing")
        shadowOf(Looper.getMainLooper()).idleFor(DURATION_MS + 500L, TimeUnit.MILLISECONDS)
        assertEquals(1, completions.get(), "control: playback ran to its end")
        assertTrue(!player.isPlaying, "control: stopped at the end")
        assertEquals(DURATION_MS.toLong(), engine.positionMs(), "control: the playhead is at the end")
        engine.start()
        assertTrue(player.isPlaying, "start after completion plays again")
        assertEquals(0L, engine.positionMs(), "start after completion restarts from 0")
    }

    @Test
    fun `transport calls with nothing loaded are ignored and the duration is zero in every empty state`() = runBlocking {
        assertEquals(0L, engine.durationMs())
        engine.start(); engine.seekTo(5_000L)
        assertEquals(0L, engine.positionMs())
        assertNull(engine.livePlayer)
        assertNull(loadOnce())
        assertEquals(DURATION_MS.toLong(), engine.durationMs(), "control: loaded")
        engine.release()
        assertEquals(0L, engine.durationMs()); assertEquals(0L, engine.positionMs())
        engine.start(); engine.seekTo(7_000L)
        assertEquals(0L, engine.positionMs())
        assertNull(engine.livePlayer, "start and seekTo with nothing loaded create nothing")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-doc-table.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
