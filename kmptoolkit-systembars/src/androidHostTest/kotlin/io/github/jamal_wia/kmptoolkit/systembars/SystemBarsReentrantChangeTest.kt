package io.github.jamal_wia.kmptoolkit.systembars

import android.app.Application
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * A configuration change made from inside one of the controller's own window writes is the newest one, so the
 * window ends on it. Below API 30 the bar writes go through window flags, which call the activity back.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [24, 28])
class SystemBarsReentrantChangeTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val built: MutableList<ActivityController<ReactingWindowActivity>> = mutableListOf()

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        built.forEach { it.close() }
    }

    @Test
    fun `a change made from inside a window write of an earlier change wins on every property`() {
        val controller: SystemBarsController =
            createSystemBarsController(activityAccess, SystemBarsConfig.ForDarkBackground)
        val activity: ReactingWindowActivity =
            Robolectric.buildActivity(ReactingWindowActivity::class.java).also { built.add(it) }.setup().get()
        var changes = 0
        activity.onAttributes = {
            changes++
            controller.setBaseConfig(SystemBarsConfig.ForDarkBackground)
        }

        controller.setBaseConfig(SystemBarsConfig.ForLightBackground)

        assertEquals(1, changes, "control: the second change ran from inside a write of the first")
        val insets = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        assertEquals(
            listOf(false, false),
            listOf(insets.isAppearanceLightStatusBars, insets.isAppearanceLightNavigationBars),
            "the window must show the configuration the controller holds",
        )
        controller.release()
    }
}
