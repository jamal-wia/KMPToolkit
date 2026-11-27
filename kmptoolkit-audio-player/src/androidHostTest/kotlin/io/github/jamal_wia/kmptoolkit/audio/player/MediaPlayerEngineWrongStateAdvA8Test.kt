package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8: a platform in the wrong state. Contract sources: PlaybackEngine "Transport and settings calls
 * tolerate the wrong state and do not throw ([start], [pause], [seekTo], [setSpeed], [setVolume], [setLooping]): swallow the
 * platform's 'illegal state'" and "[durationMs], [positionMs] ... return `0` when unknown".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA8WrongStateShadowMediaPlayer::class])
class MediaPlayerEngineWrongStateAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AdvA8WrongStateShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA8WrongStateShadowMediaPlayer.reset()
    }

    @Test
    fun `every transport settings and getter call swallows the platform's illegal state`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val ended: Throwable? = coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
            loading.await()
        }
        assertNull(ended, "control: the load succeeds")
        assertEquals(10_000L, engine.durationMs(), "control: the getter answers while the platform is in a good state")
        AdvA8WrongStateShadowMediaPlayer.failure.set(IllegalStateException("the platform is in the wrong state"))
        engine.start()
        engine.pause()
        engine.seekTo(5_000L)
        engine.setSpeed(1.5f)
        engine.setVolume(0.3f)
        engine.setLooping(true)
        assertEquals(0L, engine.durationMs(), "unknown duration is 0")
        assertEquals(0L, engine.positionMs(), "unknown position is 0")
        val reached: Map<String, Int> = AdvA8WrongStateShadowMediaPlayer.reached.mapValues { it.value.get() }
        for (name: String in listOf("isPlaying", "seekTo", "setVolume", "setLooping", "getCurrentPosition", "getDuration")) {
            assertTrue((reached[name] ?: 0) >= 1, "control: the platform's $name was reached and threw ($reached)")
        }
        AdvA8WrongStateShadowMediaPlayer.reset()
        engine.release()
        letQueuedFreesRun(engine)
    }

    private companion object {
        const val URL: String = "https://example.test/wrong-state-a8.mp3"
    }
}
