package io.github.jamal_wia.kmptoolkit.systembars

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Breaker round 1 of group SYNC-2 (ticket 7.0.0, plan row SB-1): `requested` of [AndroidScreenWakeLockController] moved
 * from a `@Volatile` Boolean to a state cell, which drops a write equal to the value it holds. Contract (class KDoc):
 * the value is recorded on the caller's thread at the call, every main-thread pass applies the latest one, so the LAST
 * CALL wins regardless of the order the passes run. These interleavings put an equal-value call (a write the cell
 * drops) between a queued background pass and an inline main-thread call, where a lost or stale value would show.
 */
@RunWith(AndroidJUnit4::class)
class WakeLockEqualWriteBreakerR1Test {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val controllers: MutableList<ActivityController<Activity>> = mutableListOf()

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        controllers.forEach { controller -> controller.close() }
    }

    private fun resumedActivity(): ActivityController<Activity> =
        Robolectric.buildActivity(Activity::class.java).also { controllers.add(it) }.create().resume()

    private fun Activity.hasKeepScreenOnFlag(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    private fun offMain(block: () -> Unit) {
        val worker: Thread = thread { block() }
        worker.join(10_000)
        assertFalse(worker.isAlive, "the background call returned")
    }

    @Test
    fun `an equal hold queued from the background does not outlive a later release on main`() {
        val activity: Activity = resumedActivity().get()
        val controller: AndroidScreenWakeLockController = AndroidScreenWakeLockController(activityAccess)
        controller.setKeepScreenOn(true)
        assertTrue(activity.hasKeepScreenOnFlag(), "control: the inline hold applied")

        offMain { controller.setKeepScreenOn(true) } // equal to the recorded value: the cell stores nothing
        controller.setKeepScreenOn(false) // inline release
        assertFalse(activity.hasKeepScreenOnFlag(), "control: the inline release applied")
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(activity.hasKeepScreenOnFlag(), "the last call was a release; the queued equal hold must not win")
    }

    @Test
    fun `a background release then an equal-to-start hold leaves the hold applied once the queue drains`() {
        val activity: Activity = resumedActivity().get()
        val controller: AndroidScreenWakeLockController = AndroidScreenWakeLockController(activityAccess)
        controller.setKeepScreenOn(true)

        offMain { controller.setKeepScreenOn(false) }
        offMain { controller.setKeepScreenOn(true) }
        offMain { controller.setKeepScreenOn(true) } // equal: dropped by the cell
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.hasKeepScreenOnFlag(), "the last call was a hold")

        controller.setKeepScreenOn(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.hasKeepScreenOnFlag(), "one release undoes the hold however many equal holds were queued")
    }

    @Test
    fun `equal releases queued from the background never clear a window the controller re-holds on main`() {
        val activity: Activity = resumedActivity().get()
        val controller: AndroidScreenWakeLockController = AndroidScreenWakeLockController(activityAccess)

        offMain { controller.setKeepScreenOn(false) } // equal to the initial value: dropped by the cell
        offMain { controller.setKeepScreenOn(false) }
        controller.setKeepScreenOn(true) // inline
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.hasKeepScreenOnFlag(), "the last call was a hold; queued equal releases must not clear it")
    }
}
