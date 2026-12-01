package io.github.jamal_wia.kmptoolkit.permission

import android.app.Activity
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.ActivitySubscription
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenLauncher
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * The wait that follows a system screen (`openAndAwaitReturn`) removes its resume listener on every way out:
 * the user coming back, the caller cancelling, the launcher refusing or throwing. The handle a consumer's
 * [ActivityAccess] returns is never compared: here its `equals` and `hashCode` throw, and in the second shape
 * every handle is `equals` to every other one, so a cell that compared handles would skip a cancel.
 */
@RunWith(AndroidJUnit4::class)
class ReturnWaitListenerReleaseEveryExitTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val real: ActivityAccess = createActivityAccess(application)
    private val activities: MutableList<ActivityController<out Activity>> = mutableListOf()
    private val armed: AtomicInteger = AtomicInteger(0)
    private val cancels: AtomicInteger = AtomicInteger(0)

    private class Handle(private val inner: ActivitySubscription, private val cancels: AtomicInteger, private val throwing: Boolean) :
        ActivitySubscription {
        private var done: Boolean = false

        override fun cancel() {
            inner.cancel()
            if (!done) {
                done = true
                cancels.incrementAndGet()
            }
        }

        override fun equals(other: Any?): Boolean = if (throwing) throw IllegalStateException("equals") else other is Handle

        override fun hashCode(): Int = if (throwing) throw IllegalStateException("hashCode") else 0
    }

    private fun access(throwing: Boolean): ActivityAccess = object : ActivityAccess by real {
        override fun addOnActivityResumedListener(listener: (Activity) -> Unit): ActivitySubscription {
            armed.incrementAndGet()
            return Handle(real.addOnActivityResumedListener(listener), cancels, throwing)
        }
    }

    private fun controller(access: ActivityAccess, launcher: SystemScreenLauncher): PermissionController =
        createPermissionController(
            context = application,
            storage = InMemoryKeyValueStorage(),
            activityAccess = access,
            host = ActivityResultPermissionRequestHost(access),
            systemScreenLauncher = launcher,
        )

    private fun resumedScreen(): ActivityController<ComponentActivity> =
        Robolectric.buildActivity(ComponentActivity::class.java).also { activities += it }.setup()

    @AfterTest
    fun tearDown() {
        real.release()
        activities.forEach { it.close() }
    }

    @Test
    fun cancellingTheCallerWhileSettingsIsOpenCancelsTheListenerOfAThrowingHandle() = runTest(UnconfinedTestDispatcher()) {
        resumedScreen()
        val call = async { runCatching { controller(access(throwing = true), SystemScreenLauncher { true }).request(AndroidPermission.Overlay) } }
        assertTrue(armed.get() >= 1, "control: the wait subscribed a resume listener")
        assertTrue(cancels.get() < armed.get(), "control: a listener is still subscribed while the wait is open (added=${armed.get()}, cancelled=${cancels.get()})")
        call.cancelAndJoin()
        assertEquals(armed.get(), cancels.get(), "the cancelled wait removed its listener (added=${armed.get()})")
    }

    @Test
    fun aLauncherThatRefusesStillCancelsTheListenerOfAThrowingHandle() = runTest(UnconfinedTestDispatcher()) {
        resumedScreen()
        val outcome: Result<PermissionStatus> =
            runCatching { controller(access(throwing = true), SystemScreenLauncher { false }).request(AndroidPermission.Overlay) }
        assertTrue(outcome.isSuccess, "the request failed with ${outcome.exceptionOrNull()}")
        assertTrue(armed.get() >= 1, "control: the wait subscribed a resume listener")
        assertEquals(armed.get(), cancels.get(), "every listener was cancelled (added=${armed.get()})")
    }

    @Test
    fun aLauncherThatThrowsStillCancelsTheListenerOfAThrowingHandle() = runTest(UnconfinedTestDispatcher()) {
        resumedScreen()
        val launcher = SystemScreenLauncher { throw IllegalStateException("launcher") }
        val outcome: Result<PermissionStatus> =
            runCatching { controller(access(throwing = true), launcher).request(AndroidPermission.Overlay) }
        assertTrue(outcome.isSuccess, "the request failed with ${outcome.exceptionOrNull()}")
        assertTrue(armed.get() >= 1, "control: the wait subscribed a resume listener")
        assertEquals(armed.get(), cancels.get(), "every listener was cancelled (added=${armed.get()})")
    }

    @Test
    fun handlesThatAreAllEqualEachGetTheirOwnCancel() = runTest(UnconfinedTestDispatcher()) {
        val screen: ActivityController<ComponentActivity> = resumedScreen()
        val controller: PermissionController = controller(access(throwing = false), SystemScreenLauncher { true })
        repeat(3) {
            val call = async { runCatching { controller.request(AndroidPermission.Overlay) } }
            screen.pause()
            screen.resume()
            assertTrue(call.await().isSuccess, "round $it succeeded")
        }
        assertTrue(armed.get() >= 3, "control: one listener per wait (added=${armed.get()})")
        assertEquals(armed.get(), cancels.get(), "every listener was cancelled (added=${armed.get()})")
    }
}
