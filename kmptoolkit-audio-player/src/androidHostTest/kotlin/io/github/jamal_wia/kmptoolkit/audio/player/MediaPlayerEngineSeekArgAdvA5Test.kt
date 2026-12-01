package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A `MediaPlayer` shadow that records the integer every `seekTo(int)` received, before the stock shadow clamps it. */
@Implements(MediaPlayer::class)
class AdvA5SeekRecordingShadowMediaPlayer : ShadowMediaPlayer() {
    val seeks: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList()

    @Implementation
    override fun seekTo(seekTo: Int) {
        seeks.add(seekTo)
        super.seekTo(seekTo)
    }
}

/**
 * Round 5, contract lawyer: docs/kmptoolkit-audio-player/05-platform-notes.md "Seek range": "the engine saturates the
 * target to `0..Int.MAX_VALUE` rather than truncating it", and PlaybackEngine.seekTo "the engine clamps or ignores it".
 * The stock shadow clamps whatever it is given, so only the integer handed to the platform shows whether the engine did.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA5SeekRecordingShadowMediaPlayer::class])
class MediaPlayerEngineSeekArgAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        engine.release()
    }

    @Test
    fun `the platform receives the saturated integer for every long target`() = runBlocking {
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())
        }
        val shadow: AdvA5SeekRecordingShadowMediaPlayer = Shadow.extract(assertNotNull(engine.livePlayer))
        val expected: Map<Long, Int> = linkedMapOf(
            Long.MIN_VALUE to 0, -1L to 0, 0L to 0, 1L to 1, 4_000L to 4_000,
            Int.MAX_VALUE.toLong() to Int.MAX_VALUE,
            Int.MAX_VALUE.toLong() + 1L to Int.MAX_VALUE,
            (1L shl 32) + 5L to Int.MAX_VALUE, // would wrap to a tiny value if truncated
            (1L shl 33) to Int.MAX_VALUE, // would wrap to 0
            Long.MAX_VALUE / 1_000_000L to Int.MAX_VALUE,
            Long.MAX_VALUE to Int.MAX_VALUE,
        )
        for ((target: Long, want: Int) in expected) {
            shadow.seeks.clear()
            engine.seekTo(target)
            assertEquals(listOf(want), shadow.seeks.toList(), "seekTo($target) must reach the platform as $want")
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-seek-arg.mp3"
    }
}
