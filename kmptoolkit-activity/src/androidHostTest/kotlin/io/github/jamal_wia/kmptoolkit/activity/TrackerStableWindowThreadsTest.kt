package io.github.jamal_wia.kmptoolkit.activity

import android.app.Activity
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * One window stays resumed the whole time while a second one pauses and resumes three hundred times on the
 * main thread and four real threads ask the tracker for "the activity that is resumed right now": the answer
 * is never `null` and never a destroyed activity, whatever the interleaving. Every blink is met at a barrier,
 * so each thread asks while the second window is paused, while it goes through both transitions and while it
 * is resumed again.
 */
@RunWith(AndroidJUnit4::class)
class TrackerStableWindowThreadsTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val tracker = LifecycleActivityTracker(application).also { it.register() }
    private val controllers: MutableList<ActivityController<Activity>> = mutableListOf()

    @AfterTest
    fun tearDown() {
        tracker.release()
        controllers.forEach { it.close() }
    }

    @Test
    fun `a window that stays resumed is always the answer to threads while another window blinks`() {
        val stable: ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java).also { controllers += it }.setup()
        val blinking: ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java).also { controllers += it }.setup()
        val barrier = CyclicBarrier(SAMPLERS + 1)
        val problems = ConcurrentLinkedQueue<String>()
        val samples = java.util.concurrent.atomic.AtomicInteger()
        fun sample() {
            val seen: Activity? = tracker.withActivity { it }
            samples.incrementAndGet()
            if (seen == null) problems += "null although a window stayed resumed"
            else if (seen.isDestroyed) problems += "a destroyed activity"
        }
        // A hang guard only: the barrier breaks, and the run fails, when a party never arrives.
        fun meet() {
            barrier.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)
        }
        val threads: List<Thread> = List(SAMPLERS) {
            Thread {
                repeat(BLINKS) {
                    meet()
                    sample() // the second window is paused
                    meet()
                    repeat(SAMPLES_PER_TRANSITION) { sample() } // against the resume and the next pause
                    meet()
                    sample() // the second window is resumed again
                    meet()
                }
            }.also { it.isDaemon = true; it.start() }
        }
        repeat(BLINKS) {
            blinking.pause()
            meet()
            meet()
            blinking.resume()
            blinking.pause()
            blinking.resume()
            meet()
            meet()
        }
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(HANG_GUARD_SECONDS)) }
        assertTrue(threads.none { it.isAlive }, "a sampling thread did not end")
        assertEquals(SAMPLERS * BLINKS * (SAMPLES_PER_TRANSITION + 2), samples.get(), "control: every sample was taken")
        assertTrue(problems.isEmpty(), "${problems.size} bad answers, first: ${problems.firstOrNull()}")
        assertTrue(stable.get().let { !it.isFinishing })
    }

    private companion object {
        const val SAMPLERS: Int = 4
        const val BLINKS: Int = 300
        const val SAMPLES_PER_TRANSITION: Int = 8
        const val HANG_GUARD_SECONDS: Long = 60L
    }
}
