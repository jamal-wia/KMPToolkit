// r6-Q12: copy to kmptoolkit-systembars/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/systembars/WakeLockRefusingWindowQBreakerR6Test.kt (package ...systembars) then:
// cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-systembars:testAndroidHostTest --tests 'io.github.jamal_wia.kmptoolkit.systembars.WakeLockRefusingWindowQBreakerR6Test' --rerun   (2 of 4 red: the two where the NEWEST window refuses)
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

/** An activity whose window write fails on demand, the way `WindowManager.updateViewLayout` does for a decor that was just removed. */
class RefusingWriteActivity : Activity() {
    // Plain fields: a Robolectric activity is only ever driven from the test (main) thread.
    var failWrites: Boolean = false

    /** How many writes were refused: the control that the refusal is really reached by the code under test. */
    var refusals: Int = 0

    override fun onWindowAttributesChanged(params: WindowManager.LayoutParams) {
        super.onWindowAttributesChanged(params)
        if (failWrites) refusals++
        if (failWrites) throw IllegalArgumentException("View=DecorView not attached to window manager")
    }
}

/**
 * ScreenWakeLockController KDoc (AndroidScreenWakeLockController): "With several windows of the app resumed together ...
 * a hold puts the flag on every resumed window at once", and "A release takes the flag off every live window listed here at
 * once, resumed or not; only a window that cannot be written any more (finishing, destroyed, collected) is dropped".
 * A window the platform refuses to write is one that cannot be written any more: it is dropped, and it must not keep the
 * other windows of the app awake (a flag nobody will ever clear again).
 */
@RunWith(AndroidJUnit4::class)
class WakeLockRefusingWindowQBreakerR6Test {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val controllers: MutableList<ActivityController<*>> = mutableListOf()
    private val looper = shadowOf(Looper.getMainLooper())

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        controllers.forEach { it.close() }
    }

    private fun Activity.flagged(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    private fun resumedWindow(): RefusingWriteActivity =
        Robolectric.buildActivity(RefusingWriteActivity::class.java).also { controllers.add(it) }.setup().get()

    private fun releaseLeavesHealthyWindowAlone(refusingFirst: Boolean) {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val first: RefusingWriteActivity = resumedWindow()
        val second: RefusingWriteActivity = resumedWindow()
        val refusing: RefusingWriteActivity = if (refusingFirst) first else second
        val healthy: RefusingWriteActivity = if (refusingFirst) second else first
        wake.setKeepScreenOn(true)
        looper.idle()
        assertTrue(refusing.flagged() && healthy.flagged(), "control: the hold reached both windows")

        refusing.failWrites = true
        val outcome: Result<Unit> = runCatching { wake.setKeepScreenOn(false); looper.idle() }
        refusing.failWrites = false

        assertTrue(refusing.refusals > 0, "control: the refusing window was never written during the release, the test proved nothing")
        assertFalse(healthy.flagged(), "the release stopped at the refusing window and left the healthy one awake (refusing first=$refusingFirst, threw: ${outcome.exceptionOrNull()})")
    }

    private fun holdReachesHealthyWindow(refusingFirst: Boolean) {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val first: RefusingWriteActivity = resumedWindow()
        val second: RefusingWriteActivity = resumedWindow()
        val refusing: RefusingWriteActivity = if (refusingFirst) first else second
        val healthy: RefusingWriteActivity = if (refusingFirst) second else first
        refusing.failWrites = true

        val outcome: Result<Unit> = runCatching { wake.setKeepScreenOn(true); looper.idle() }
        refusing.failWrites = false

        assertTrue(refusing.refusals > 0, "control: the refusing window was never written during the hold, the test proved nothing")
        assertTrue(healthy.flagged(), "the hold stopped at the refusing window and never reached the healthy one (refusing first=$refusingFirst, threw: ${outcome.exceptionOrNull()})")
        // Control that the flag can be taken off again once the refusal ends, so the check above is about the hold alone.
        wake.setKeepScreenOn(false)
        looper.idle()
        assertFalse(healthy.flagged(), "control: the release clears the healthy window")
    }

    @Test
    fun `a release takes the flag off the healthy window when the older window refuses the write`() = releaseLeavesHealthyWindowAlone(refusingFirst = true)

    @Test
    fun `a release takes the flag off the healthy window when the newest window refuses the write`() = releaseLeavesHealthyWindowAlone(refusingFirst = false)

    @Test
    fun `a hold reaches the healthy window when the older window refuses the write`() = holdReachesHealthyWindow(refusingFirst = true)

    @Test
    fun `a hold reaches the healthy window when the newest window refuses the write`() = holdReachesHealthyWindow(refusingFirst = false)
}
