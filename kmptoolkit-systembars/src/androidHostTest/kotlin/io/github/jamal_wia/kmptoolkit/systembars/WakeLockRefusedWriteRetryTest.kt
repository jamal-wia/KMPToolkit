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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/** An activity that counts window writes and refuses them on demand. */
class CountingRefusalActivity : Activity() {
    // Plain fields: a Robolectric activity is only ever driven from the test (main) thread.
    var refuse: Boolean = false
    var writes: Int = 0

    override fun onWindowAttributesChanged(params: WindowManager.LayoutParams) {
        super.onWindowAttributesChanged(params)
        writes++
        if (refuse) throw IllegalArgumentException("View=DecorView not attached to window manager")
    }
}

/** 05-platform-notes.md: a refused release is repeated when that window resumes, and nothing is thrown. */
@RunWith(AndroidJUnit4::class)
class WakeLockRefusedWriteRetryTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val controllers: MutableList<ActivityController<CountingRefusalActivity>> = mutableListOf()
    private val looper = shadowOf(Looper.getMainLooper())

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        controllers.forEach { it.close() }
    }

    private fun resumedWindow(): ActivityController<CountingRefusalActivity> =
        Robolectric.buildActivity(CountingRefusalActivity::class.java).also { controllers.add(it) }.setup()

    private fun Activity.flagged(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    @Test
    fun `a refused release is written again at the next resume and only once`() {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val controller: ActivityController<CountingRefusalActivity> = resumedWindow()
        val window: CountingRefusalActivity = controller.get()
        wake.setKeepScreenOn(true)
        looper.idle()
        window.refuse = true
        wake.setKeepScreenOn(false)
        looper.idle()
        window.refuse = false
        val before: Int = window.writes

        controller.pause().resume()
        looper.idle()
        val afterRetry: Int = window.writes
        assertTrue(afterRetry > before, "the owed release was not written again")
        assertFalse(window.flagged())

        controller.pause().resume()
        looper.idle()
        assertEquals(afterRetry, window.writes, "a delivered release was written once more")
    }

    @Test
    fun `a window refusing the hold at its resume does not throw and is still released`() {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val controller: ActivityController<CountingRefusalActivity> = resumedWindow()
        val window: CountingRefusalActivity = controller.get()
        controller.pause()
        wake.setKeepScreenOn(true)
        looper.idle()
        window.refuse = true
        controller.resume()
        looper.idle()
        window.refuse = false
        assertTrue(window.flagged(), "control: the refused write left the flag in the window attributes")

        wake.setKeepScreenOn(false)
        looper.idle()

        assertFalse(window.flagged())
    }
}
