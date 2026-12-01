// r7-Q14: copy to kmptoolkit-systembars/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/systembars/WakeLockReentrantReleaseQBreakerR7Test.kt (package ...systembars) then:
// cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-systembars:testAndroidHostTest --tests 'io.github.jamal_wia.kmptoolkit.systembars.WakeLockReentrantReleaseQBreakerR7Test' --rerun   (2 of 2 red)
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

/** An activity that runs a hook from its window-attributes callback, once, which the platform calls inside a flag write. */
class ReactingWindowActivity : Activity() {
    var onAttributes: (() -> Unit)? = null

    override fun onWindowAttributesChanged(params: WindowManager.LayoutParams) {
        super.onWindowAttributesChanged(params)
        val hook: (() -> Unit)? = onAttributes
        onAttributes = null
        hook?.invoke()
    }
}

/**
 * `AndroidScreenWakeLockController` KDoc: "Recording the value at the call and having every main-thread pass apply the
 * latest one makes the last call win" and "A release takes the flag off every live window listed here at once".
 * A release made on the main thread while a hold pass is still walking the resumed windows is the last call.
 */
@RunWith(AndroidJUnit4::class)
class WakeLockReentrantReleaseQBreakerR7Test {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val activityAccess: ActivityAccess = createActivityAccess(application)
    private val built: MutableList<ActivityController<*>> = mutableListOf()
    private val looper = shadowOf(Looper.getMainLooper())

    @AfterTest
    fun tearDown() {
        activityAccess.release()
        built.forEach { it.close() }
    }

    private fun Activity.flagged(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    private fun window(): ReactingWindowActivity =
        Robolectric.buildActivity(ReactingWindowActivity::class.java).also { built.add(it) }.setup().get()

    private fun releaseFromInside(reactingFirst: Boolean) {
        val wake = AndroidScreenWakeLockController(activityAccess)
        val firstController = built.size
        val first: ReactingWindowActivity = window()
        val second: ReactingWindowActivity = window()
        val reacting: ReactingWindowActivity = if (reactingFirst) first else second
        var released = 0
        reacting.onAttributes = { released++; wake.setKeepScreenOn(false) }

        wake.setKeepScreenOn(true)
        looper.idle()
        assertEquals(1, released, "control: the release ran from inside a write of the hold pass")
        val immediately: List<Boolean> = listOf(first.flagged(), second.flagged())

        // Whatever a caller or the user can still do: release again, and send every window away and back.
        wake.setKeepScreenOn(false)
        built.drop(firstController).forEach { controller: ActivityController<*> -> controller.pause().resume() }
        looper.idle()
        val afterwards: List<Boolean> = listOf(first.flagged(), second.flagged())

        val off: List<Boolean> = listOf(false, false)
        assertEquals(
            listOf(off, off),
            listOf(immediately, afterwards),
            "the last call was a release, yet windows keep the screen on (immediately, then after a repeated release " +
                "and a pause and resume of each; reacting first=$reactingFirst)",
        )
    }

    @Test
    fun `a release from inside the first window write of a hold wins`() = releaseFromInside(reactingFirst = true)

    @Test
    fun `a release from inside the second window write of a hold wins`() = releaseFromInside(reactingFirst = false)
}
