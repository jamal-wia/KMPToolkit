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
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/**
 * `AndroidScreenWakeLockController` KDoc: the last call wins, also when it is made from inside one of the
 * controller's own window writes, and a release does not take the flag off a window another controller holds.
 */
@RunWith(AndroidJUnit4::class)
class WakeLockReentrantCallTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val built: MutableList<ActivityController<ReactingWindowActivity>> = mutableListOf()
    private val looper = shadowOf(Looper.getMainLooper())

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        built.forEach { it.close() }
    }

    private fun window(): ActivityController<ReactingWindowActivity> =
        Robolectric.buildActivity(ReactingWindowActivity::class.java).also { built.add(it) }.setup()

    private fun flags(): List<Boolean> = built.map { controller: ActivityController<ReactingWindowActivity> ->
        (controller.get().window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
    }

    @Test
    fun `a hold made from inside a window write of a release wins`() {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val first: ReactingWindowActivity = window().get()
        val second: ReactingWindowActivity = window().get()
        wake.setKeepScreenOn(true)
        var calls = 0
        second.onAttributes = { calls++; wake.setKeepScreenOn(true) }
        first.onAttributes = { calls++ }

        wake.setKeepScreenOn(false)
        looper.idle()

        assertEquals(2, calls, "control: both windows were written by the release")
        assertEquals(listOf(true, true), flags())
        wake.setKeepScreenOn(false)
        assertEquals(listOf(false, false), flags())
    }

    @Test
    fun `a release made from inside the write of a newly resumed window wins`() {
        val wake = AndroidScreenWakeLockController(activityAccess)
        window()
        wake.setKeepScreenOn(true)
        val late: ActivityController<ReactingWindowActivity> =
            Robolectric.buildActivity(ReactingWindowActivity::class.java).also { built.add(it) }.create()
        var released = 0
        late.start()
        late.get().onAttributes = { released++; wake.setKeepScreenOn(false) }

        late.resume()
        looper.idle()

        assertEquals(1, released, "control: the release ran from inside the resume write")
        assertEquals(listOf(false, false), flags())
    }

    @Test
    fun `another controller released from inside the write of a newly resumed window leaves it flagged`() {
        val holding = AndroidScreenWakeLockController(activityAccess)
        val other = AndroidScreenWakeLockController(activityAccess)
        window()
        // The order matters: the first subscriber writes a new window first.
        holding.setKeepScreenOn(true)
        other.setKeepScreenOn(true)
        val late: ActivityController<ReactingWindowActivity> =
            Robolectric.buildActivity(ReactingWindowActivity::class.java).also { built.add(it) }.create()
        var released = 0
        late.start()
        late.get().onAttributes = { released++; other.setKeepScreenOn(false) }

        late.resume()
        looper.idle()

        assertEquals(1, released, "control: the release ran from inside the other controller's write")
        assertEquals(listOf(true, true), flags())
        holding.setKeepScreenOn(false)
        assertEquals(listOf(false, false), flags())
    }
}
