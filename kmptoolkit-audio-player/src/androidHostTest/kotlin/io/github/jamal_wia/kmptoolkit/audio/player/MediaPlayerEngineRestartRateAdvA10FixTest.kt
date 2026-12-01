package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The rate on the engine's own restart after a superseded end (competition unit A, round 10). Contract sources: the
 * Android platform notes ("the engine starts the MediaPlayer again at the last rate setSpeed asked for"; "The rate is
 * pushed only while playing"; "A rate ... that the device's PlaybackParams refuses is ignored").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA10FixShadowMediaPlayer::class])
class MediaPlayerEngineRestartRateAdvA10FixTest {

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

    private suspend fun close(loaded: AdvA10FixLoaded) {
        loaded.engine.release()
        letQueuedFreesRun(loaded.engine)
    }

    @Test
    fun `a rate set while paused at a queued end neither restarts nor reaches the platform`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.pause()
        loaded.engine.seekTo(0L)
        loaded.engine.setSpeed(2f)
        idle()
        assertEquals(1, loaded.delivered.get(), "control: the end was delivered")
        assertEquals(1, loaded.shadow.starts.get(), "no restart while paused")
        assertEquals(0, loaded.shadow.rateAssignments.get(), "a paused platform is not told a rate")
        loaded.engine.start()
        loaded.engine.setSpeed(3f)
        assertEquals(1, loaded.shadow.rateAssignments.get(), "control: a playing platform is counted")
        close(loaded)
    }

    @Test
    fun `a pause from another thread inside the restart leaves the platform paused and untold`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.setSpeed(2f)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        val paused = AtomicBoolean(false)
        AdvA10FixShadowMediaPlayer.afterStart.set {
            val other: Thread = thread(name = "adv-a10-fix-pause") { loaded.engine.pause() }
            other.join(HANG_BOUND_MS)
            paused.set(!other.isAlive)
        }
        idle()
        AdvA10FixShadowMediaPlayer.afterStart.set(null)
        assertTrue(paused.get(), "control: the pause ran inside the restart")
        assertEquals(2, loaded.shadow.starts.get(), "control: the engine restarted")
        assertFalse(loaded.shadow.playingNow, "the latest of start and pause wins")
        assertEquals(0, loaded.shadow.rateAssignmentsWhileNotPlaying.get(), "assigning a rate would start the platform")
        close(loaded)
    }

    @Test
    fun `a rate the device refuses on the restart is ignored and playback goes on`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        AdvA10FixShadowMediaPlayer.refuseRates.set(setOf(2f))
        loaded.engine.setSpeed(2f)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        idle()
        assertEquals(2, loaded.shadow.starts.get(), "control: the engine restarted")
        assertEquals(1, loaded.shadow.rateAssignments.get(), "control: the restart offered the rate and was refused")
        assertTrue(loaded.shadow.playingNow, "playback goes on")
        assertEquals(0, loaded.completions.get())
        loaded.nativeEnd()
        idle()
        assertEquals(1, loaded.completions.get(), "the next end is reported")
        close(loaded)
    }

    @Test
    fun `a restart with no rate ever asked for touches no playback params`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        idle()
        assertEquals(2, loaded.shadow.starts.get(), "control: the engine restarted")
        assertEquals(0, loaded.shadow.rateAssignments.get())
        close(loaded)
    }

    @Test
    fun `a rate set from another thread during the restart wins`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.setSpeed(2f)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        idle()
        assertEquals(2f, loaded.shadow.rate, "control: with nobody in between the restart plays at the remembered rate")
        val set = AtomicBoolean(false)
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        AdvA10FixShadowMediaPlayer.atRateRead.set {
            val other: Thread = thread(name = "adv-a10-fix-speed") { loaded.engine.setSpeed(3f) }
            other.join(HANG_BOUND_MS)
            set.set(!other.isAlive)
        }
        idle()
        assertTrue(set.get(), "control: the other rate was set inside the restart")
        assertEquals(3, loaded.shadow.starts.get(), "control: the engine restarted both times")
        assertEquals(3f, loaded.shadow.rate, "the latest rate asked for is the one the platform plays at")
        close(loaded)
    }

    @Test
    fun `a pause during the restart survives a state error from the rate assignment`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.setSpeed(2f)
        loaded.engine.start()
        loaded.nativeEnd()
        loaded.engine.seekTo(0L)
        val paused = AtomicBoolean(false)
        AdvA10FixShadowMediaPlayer.failRateAssignments.set(true)
        AdvA10FixShadowMediaPlayer.beforeStart.set {
            val other: Thread = thread(name = "adv-a10-fix-pause-before-start") { loaded.engine.pause() }
            other.join(HANG_BOUND_MS)
            paused.set(!other.isAlive)
        }
        idle()
        assertTrue(paused.get(), "control: the pause ran inside the restart")
        assertEquals(1, loaded.shadow.rateAssignments.get(), "control: the rate assignment was attempted")
        assertFalse(loaded.shadow.playingNow, "the pause is applied")
        close(loaded)
        assertEquals(1, loaded.shadow.releases.get(), "freed once")
    }

    private companion object {
        /** A hang bound for a join, never asserted as a time. */
        const val HANG_BOUND_MS: Long = 10_000L
    }
}
