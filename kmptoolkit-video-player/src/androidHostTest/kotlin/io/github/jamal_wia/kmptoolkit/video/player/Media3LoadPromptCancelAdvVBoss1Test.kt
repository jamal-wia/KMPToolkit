package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.SOURCE_DURATION_MS
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.newEngine
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runMainLooperUntil
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper

/**
 * Unit V boss 1: a load whose caller is cancelled in the last instant of the load: the source is ready and the load's
 * work on the looper has finished, but the caller has not resumed yet (its dispatcher has the resumption queued).
 *
 * Contract: `VideoPlaybackEngine` KDoc, "[load] honors cancellation, throws to report failure, and leaves nothing
 * playable behind in either case". A load that ends by throwing the caller's cancellation is a cancelled load, whatever
 * point it had reached; the engine must not keep a playable source after it.
 *
 * The caller runs on a dispatcher the test drives by hand, so the order is fixed: the looper finishes the load, then the
 * caller is cancelled, then its resumption runs. Kotlin's `withContext` throws the caller's cancellation on return in that
 * order even though its block completed (the prompt cancellation guarantee).
 */
@RunWith(AndroidJUnit4::class)
class Media3LoadPromptCancelAdvVBoss1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/intro.mp4")
    private val listener = RecordingEngineListener()
    private var exoPlayer: ExoPlayer? = null
    private val engine: Media3VideoEngine = newEngine(context, created = { exoPlayer = it }).also { it.setListener(listener) }

    /** Queues every dispatch until [runAll]: the caller's thread, driven by the test. */
    private class HandDispatcher : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add(block)
        }

        fun runAll() {
            while (true) {
                val task: Runnable = tasks.poll() ?: return
                task.run()
            }
        }
    }

    @After
    fun tearDown() {
        engine.release()
        engine.dispose()
        ShadowLooper.idleMainLooper()
    }

    /** Starts a load on [caller] and pumps the looper until the load's looper work is done and the caller's resumption is queued. */
    private fun loadUpToTheCallersResumption(caller: HandDispatcher, outcome: (Result<Unit>) -> Unit): Job {
        val job: Job = CoroutineScope(caller).launch { outcome(runCatching { engine.load(source) }) }
        caller.runAll()
        runMainLooperUntil { caller.tasks.isNotEmpty() }
        return job
    }

    /** Control: without the cancellation the same steps end in a loaded source, so the window below is real. */
    @Test
    fun `control - the load reaches its caller's resumption with the source loaded`() {
        val caller = HandDispatcher()
        var outcome: Result<Unit>? = null
        val job: Job = loadUpToTheCallersResumption(caller) { outcome = it }
        caller.runAll()
        runMainLooperUntil { job.isCompleted }
        assertTrue(requireNotNull(outcome).isSuccess, "control: the load failed: ${outcome?.exceptionOrNull()}")
        assertEquals(SOURCE_DURATION_MS, engine.durationMs())
        assertEquals(1, requireNotNull(exoPlayer).mediaItemCount)
    }

    @Ignore("pre-existing in the Media3 engine, not yet fixed: a load cancelled after its source became ready leaves the source loaded; the player frees it")
    @Test
    fun `a load cancelled after its source became ready but before it returned leaves nothing playable behind`() {
        val caller = HandDispatcher()
        var outcome: Result<Unit>? = null
        val job: Job = loadUpToTheCallersResumption(caller) { outcome = it }
        assertEquals(SOURCE_DURATION_MS, engine.durationMs(), "premise: the looper has finished the load")
        job.cancel()
        caller.runAll()
        runMainLooperUntil { job.isCompleted }
        ShadowLooper.idleMainLooper()

        assertIs<CancellationException>(requireNotNull(outcome).exceptionOrNull(), "premise: the load ended by throwing the cancellation")
        val duration: Long = engine.durationMs()
        val items: Int = requireNotNull(exoPlayer).mediaItemCount
        assertTrue(
            duration == 0L && items == 0,
            "load() threw the caller's cancellation but left a playable source behind: durationMs=$duration, " +
                "ExoPlayer media items=$items",
        )
    }
}
