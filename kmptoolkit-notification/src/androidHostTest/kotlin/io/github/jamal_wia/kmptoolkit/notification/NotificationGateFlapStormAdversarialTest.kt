package io.github.jamal_wia.kmptoolkit.notification

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** A gate in front of the coalescer that fails with an `Error` has to leave nothing behind. */
@RunWith(AndroidJUnit4::class)
class NotificationGateFlapStormAdversarialTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val channel = NotificationChannelSpec(id = "flap", name = "Flap")

    private fun frame(id: String, percent: Int): LocalNotification = LocalNotification(
        title = id,
        body = "b",
        channel = channel,
        progress = NotificationProgress.Determinate(percent),
    )

    private fun notifier(permissions: PermissionController): Notifier = createNotifier(
        context, permissions, NotificationConfig(progressBucketPercent = 10, minProgressInterval = Duration.ZERO),
    )

    private fun trayProgress(id: String): Int? =
        shadowOf(manager).getNotification(id, 1)?.extras?.getInt(Notification.EXTRA_PROGRESS)

    @Test
    fun `a permission check that throws an Error propagates it and leaves nothing in flight`() {
        var failures = 1
        val controller = object : PermissionController by FakePermissionController(defaultStatus = PermissionStatus.Granted) {
            override suspend fun check(permission: Permission): PermissionStatus {
                if (failures-- > 0) throw AssertionError("the controller blew up")
                return PermissionStatus.Granted
            }
        }
        val notifier: Notifier = notifier(controller)

        assertFailsWith<AssertionError> { runBlocking { notifier.post("a", frame("a", 40)) } }

        assertEquals(NotificationResult.Posted, runBlocking { notifier.post("a", frame("a", 40)) }, "the failed attempt left a baseline or a claim behind")
        notifier.cancel("a")
        assertEquals(null, trayProgress("a"))
        assertEquals(NotificationResult.Posted, runBlocking { notifier.post("a", frame("a", 40)) })
    }
}
