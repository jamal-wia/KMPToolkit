package io.github.jamal_wia.kmptoolkit.notification

import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSError
import platform.UserNotifications.UNNotificationRequest

/**
 * The iOS notifier through the internal [NotificationCenterPort] seam: a cancel that returns is not followed
 * by a post that was already in flight.
 */
class IosNotifierConcurrencyStormAdversarialTest {

    private class Center : NotificationCenterPort {
        private val delivered: MutableSet<String> = mutableSetOf()

        override fun add(request: UNNotificationRequest, completion: (NSError?) -> Unit) {
            delivered += request.identifier
            completion(null)
        }

        override fun removeDelivered(ids: List<String>) {
            delivered.removeAll(ids.toSet())
        }

        override fun removePending(ids: List<String>) = Unit

        override fun removeAllDelivered() {
            delivered.clear()
        }

        fun snapshot(): Set<String> = delivered.toSet()
    }

    /** Holds the permission check until the test releases it, so the post is in flight for as long as it wants. */
    private class GatedPermissions(
        private val started: CompletableDeferred<Unit>,
        private val answer: CompletableDeferred<Unit>,
    ) : PermissionController {
        override suspend fun check(permission: Permission): PermissionStatus {
            started.complete(Unit)
            answer.await()
            return PermissionStatus.Granted
        }

        override suspend fun request(permission: Permission): PermissionStatus = PermissionStatus.Granted
        override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> =
            permissions.associateWith { PermissionStatus.Granted }

        override fun observe(permission: Permission): Flow<PermissionStatus> = flowOf(PermissionStatus.Granted)
        override fun openSettings(permission: Permission): Boolean = false
    }

    private fun note(percent: Int?): LocalNotification = LocalNotification(
        title = "T",
        body = "B",
        channel = NotificationChannelSpec("c", "C"),
        progress = percent?.let { NotificationProgress.Determinate(it) },
    )

    @Test
    fun `a cancel issued while a post of the id is in flight leaves the id not showing`() {
        val center = Center()
        val started = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val coalescer = ProgressCoalescer(bucketPercent = 10, minInterval = Duration.ZERO)
        val notifier: Notifier = IosNotifier(GatedPermissions(started, answer), coalescer, center)

        runBlocking {
            withTimeout(30_000) {
                val post = launch { notifier.post("x", note(50)) }
                started.await()
                notifier.cancel("x")
                answer.complete(Unit)
                post.join()
            }
        }

        assertEquals(emptySet(), center.snapshot(), "the post landed after the cancel returned")
        assertEquals(0, coalescer.claimCountForTest(), "claim leaked")
    }
}
