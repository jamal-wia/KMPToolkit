package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What a seek is ordered against, and what its record survives (competition unit A, round 10). Contract sources: the
 * Android platform notes ("The engine records a seek under the same lock it reports under"; "A seekTo may wait for a
 * report already running, and a report never waits for anything"; "a seek the platform refuses (it leaves an earlier
 * accepted seek in effect)") and PlaybackEngine "Every method except load returns without waiting for native work".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA10FixShadowMediaPlayer::class])
class MediaPlayerEngineSeekLockAdvA10FixTest {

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

    private fun CountDownLatch.awaitBounded(bound: Long = HANG_BOUND_SECONDS): Boolean = await(bound, TimeUnit.SECONDS)

    @Test
    fun `callbacks and release go through while another thread sits in the platform seek`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        loaded.engine.start()
        val parked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val resumedInTime = AtomicBoolean(false)
        AdvA10FixShadowMediaPlayer.insideSeek.set {
            parked.countDown()
            // Bounded: with a lock held across the platform call the looper below blocks until this gives up.
            resumedInTime.set(resume.awaitBounded(PARK_BOUND_SECONDS))
        }
        val seeker: Thread = thread(name = "adv-a10-fix-seek") { loaded.engine.seekTo(0L) }
        assertTrue(parked.awaitBounded(), "control: the platform seek parked")

        loaded.nativeEnd()
        android.os.Handler(Looper.getMainLooper()).post {
            loaded.shadow.info.get()?.onInfo(loaded.player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        }
        idle()
        assertTrue(seeker.isAlive, "an end and a stall were delivered while the seek was still parked")
        assertEquals(1, loaded.delivered.get(), "control: the end was delivered")
        assertEquals(1, loaded.stalls.get(), "control: the stall was reported")
        val releaser: Thread = thread(name = "adv-a10-fix-release") { loaded.engine.release() }
        releaser.join(HANG_BOUND_SECONDS * 1_000L)
        assertFalse(releaser.isAlive, "release returned")
        assertTrue(seeker.isAlive, "release returned while the seek was still parked")

        resume.countDown()
        seeker.join(HANG_BOUND_SECONDS * 1_000L)
        assertFalse(seeker.isAlive, "the seek returned")
        assertTrue(resumedInTime.get(), "the test, not the park's own bound, resumed the seek")
        letQueuedFreesRun(loaded.engine)
        assertEquals(1, loaded.shadow.releases.get(), "freed once")
    }

    @Test
    fun `a seek from another thread waits for a report that is running`(): Unit = runBlocking {
        val loaded: AdvA10FixLoaded = advA10FixLoad(context)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val reportDone = AtomicBoolean(false)
        loaded.engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                entered.countDown()
                finish.awaitBounded()
                reportDone.set(true)
            }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        loaded.engine.start()
        val fire: MediaPlayer.OnCompletionListener = checkNotNull(loaded.shadow.completion.get())
        val reporter: Thread = thread(name = "adv-a10-fix-report") { fire.onCompletion(loaded.player) }
        assertTrue(entered.awaitBounded(), "control: the report is running")
        val returnedAfterTheReport = AtomicBoolean(false)
        val seeker: Thread = thread(name = "adv-a10-fix-seek") {
            loaded.engine.seekTo(0L)
            returnedAfterTheReport.set(reportDone.get())
        }
        try {
            pumpLooperUntil("the seek to park", bound = HANG_BOUND_SECONDS.seconds) {
                seeker.state == Thread.State.WAITING || seeker.state == Thread.State.TERMINATED
            }
            assertEquals(Thread.State.WAITING, seeker.state, "the seek waits for the report")
        } finally {
            finish.countDown()
            seeker.join(HANG_BOUND_SECONDS * 1_000L)
            reporter.join(HANG_BOUND_SECONDS * 1_000L)
        }
        assertFalse(seeker.isAlive, "the seek returned")
        assertFalse(reporter.isAlive, "the report returned")
        assertTrue(returnedAfterTheReport.get(), "the seek returned after onCompleted had returned")
        loaded.engine.release()
        letQueuedFreesRun(loaded.engine)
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

    private companion object {
        /** Hang bounds of waits for real threads, never asserted as times. */
        const val HANG_BOUND_SECONDS: Long = 10L
        const val PARK_BOUND_SECONDS: Long = 5L
    }
}
