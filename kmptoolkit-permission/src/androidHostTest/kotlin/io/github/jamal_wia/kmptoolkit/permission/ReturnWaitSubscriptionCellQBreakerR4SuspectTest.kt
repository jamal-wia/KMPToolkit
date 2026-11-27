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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * Unit Q round 4 breaker (D-9 sweep of a listener cell the SYNC groups left, `openAndAwaitReturn`'s `subscription`
 * cell in PermissionController.android.kt, unchanged since 6.0.0). The cell holds the [ActivitySubscription] that a
 * consumer-supplied [ActivityAccess] returned; `getAndUpdate { null }` runs `equals` of that consumer object. Contract
 * (SYNC.md D-9: a cell never compares a consumer's object; ActivityAccess KDoc: cancelling stops the listener): the
 * wait's own listener must be cancelled whatever the handle's `equals` does.
 */
@RunWith(AndroidJUnit4::class)
class ReturnWaitSubscriptionCellQBreakerR4SuspectTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val real: ActivityAccess = createActivityAccess(application)
    private val activities: MutableList<ActivityController<out Activity>> = mutableListOf()
    private val armed: AtomicInteger = AtomicInteger(0)
    private val cancels: AtomicInteger = AtomicInteger(0)

    private class HostileSubscription(private val inner: ActivitySubscription, private val cancels: AtomicInteger) : ActivitySubscription {
        private var done: Boolean = false

        override fun cancel() {
            inner.cancel()
            if (!done) {
                done = true
                cancels.incrementAndGet()
            }
        }

        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer subscription")

        override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer subscription")
    }

    private val access: ActivityAccess = object : ActivityAccess by real {
        override fun addOnActivityResumedListener(listener: (Activity) -> Unit): ActivitySubscription {
            armed.incrementAndGet()
            return HostileSubscription(real.addOnActivityResumedListener(listener), cancels)
        }
    }

    @AfterTest
    fun tearDown() {
        real.release()
        activities.forEach { it.close() }
    }

    @Test
    fun aSubscriptionWhoseEqualsThrowsIsStillCancelledWhenTheWaitEnds() = runTest(UnconfinedTestDispatcher()) {
        val screen: ActivityController<ComponentActivity> =
            Robolectric.buildActivity(ComponentActivity::class.java).also { activities += it }.setup()
        val controller: PermissionController = createPermissionController(
            context = application,
            storage = InMemoryKeyValueStorage(),
            activityAccess = access,
            host = ActivityResultPermissionRequestHost(access),
            systemScreenLauncher = SystemScreenLauncher { true },
        )
        val call = async { runCatching { controller.request(AndroidPermission.Overlay) } }
        assertTrue(armed.get() >= 1, "control: the wait subscribed a resume listener")
        screen.pause() // Settings on top
        screen.resume() // the user is back
        val outcome: Result<PermissionStatus> = call.await()
        assertTrue(outcome.isSuccess, "the request failed with ${outcome.exceptionOrNull()}")
        assertEquals(armed.get(), cancels.get(), "every listener the wait added was cancelled (added=${armed.get()})")
    }
}
