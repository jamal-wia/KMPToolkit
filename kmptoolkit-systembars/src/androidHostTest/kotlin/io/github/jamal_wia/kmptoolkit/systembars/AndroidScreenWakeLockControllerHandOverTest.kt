package io.github.jamal_wia.kmptoolkit.systembars

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/** The wake-lock controller, a consumer of the activity tracker's resume listener, across an activity hand-over. */
@RunWith(AndroidJUnit4::class)
class AndroidScreenWakeLockControllerHandOverTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val controllers: MutableList<ActivityController<Activity>> = mutableListOf()
    private val looper = shadowOf(Looper.getMainLooper())

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        controllers.forEach { it.close() }
    }

    private fun Activity.hasKeepScreenOnFlag(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    private fun drain(cap: Int = 256) {
        var ran = 0
        while (ran < cap && !looper.isIdle) {
            looper.runOneTask()
            ran++
        }
    }

    @Test
    fun `a flag put on two windows while the hold was on is gone from both once the hold is released`() {
        val controller = AndroidScreenWakeLockController(activityAccess)
        val first: ActivityController<Activity> =
            Robolectric.buildActivity(Activity::class.java).also { controllers.add(it) }.create().resume()
        controller.setKeepScreenOn(true)
        assertTrue(first.get().hasKeepScreenOnFlag())

        // A second activity of the app comes on top (a settings screen, say) and gets the flag too.
        val second: ActivityController<Activity> =
            Robolectric.buildActivity(Activity::class.java).also { controllers.add(it) }.create().start()
        first.pause()
        second.resume()
        drain()
        assertTrue(second.get().hasKeepScreenOnFlag(), "the hold did not follow the user to the second window")

        controller.setKeepScreenOn(false)
        drain()
        assertFalse(second.get().hasKeepScreenOnFlag())

        // The user goes back: the first window is on screen again, with no hold wanted by anyone.
        second.pause()
        first.resume()
        drain()
        assertFalse(first.get().hasKeepScreenOnFlag(), "the first window kept the flag after the hold was released")
    }
}
