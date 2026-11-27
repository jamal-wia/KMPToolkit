package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What the record of a pending seek survives (competition unit A, round 10). Contract source: the Android platform
 * notes ("a seek the platform refuses (it leaves an earlier accepted seek in effect)").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA10FixShadowMediaPlayer::class])
class MediaPlayerEngineRefusedSeekAdvA10FixTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AdvA10FixShadowMediaPlayer.reset()
    }

    @After
    fun tearDown() {
        AdvA10FixShadowMediaPlayer.reset()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a seek to the end refused with a runtime exception leaves the earlier seek in effect`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        // A seek to the end records nothing, so only putting the earlier record back keeps the queued end dropped.
        refuseOneSeek(loaded, ADV_A10_FIX_DURATION_MS.toLong())
        idle()
        assertEquals(1, loaded.delivered.get(), "control: the end was delivered")
        assertEquals(0, loaded.completions.get(), "the end the first seek superseded is not reported")
        loaded.engine.release()
        letQueuedFreesRun(loaded.engine)
    }

    @Test
    fun `a seek refused with a runtime exception leaves no record of its own`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.start()
        refuseOneSeek(loaded, 5_000L)
        idle()
        loaded.nativeEnd()
        idle()
        assertEquals(1, loaded.completions.get(), "the next real end is reported")
        loaded.engine.release()
        letQueuedFreesRun(loaded.engine)
    }

    /** Seeks to [targetMs] while the platform refuses; how `seekTo` ends is not asserted. */
    private fun refuseOneSeek(loaded: AdvA10FixLoaded, targetMs: Long) {
        val refused = AtomicInteger()
        AdvA10FixShadowMediaPlayer.insideSeek.set {
            refused.incrementAndGet()
            throw UnsupportedOperationException("refused")
        }
        runCatching { loaded.engine.seekTo(targetMs) }
        AdvA10FixShadowMediaPlayer.insideSeek.set(null)
        assertEquals(1, refused.get(), "control: the seek was refused")
    }
}
