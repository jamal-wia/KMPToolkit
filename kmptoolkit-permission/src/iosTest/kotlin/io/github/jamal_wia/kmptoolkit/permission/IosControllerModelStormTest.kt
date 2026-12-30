@file:OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.CoreBluetooth.CBManagerStatePoweredOff
import platform.CoreBluetooth.CBManagerStatePoweredOn

/**
 * Round 9 (E1, bm): a seeded random driver over the iOS controller (every operation in every order: single and batch
 * requests, checks, answers delivered in any order and late, callers cancelled, Settings flips, activations, observers
 * started and cancelled) against an oracle that is the platform's own current value. After the dust settles the
 * controller must agree with the platform, serve one more request, and hold no listener.
 */
class IosControllerModelStormTest {

    private val permissions: List<Permission> = listOf(
        CommonPermission.Camera, CommonPermission.Microphone, CommonPermission.Contacts, CommonPermission.Notifications,
        CommonPermission.Location, CommonPermission.LocationBackground, CommonPermission.BluetoothScan,
        CommonPermission.BluetoothConnect, CommonPermission.BluetoothAdvertise, CommonPermission.Calendar,
        CommonPermission.CalendarWriteOnly, IosPermission.Tracking, IosPermission.Reminders,
    )

    private fun controller(port: ChaosIosAuthorizationPort): PermissionController =
        IosPermissionController(NoopLogger, IosPermissionOptions(), { true }, port)

    @Test
    fun `seeded random operations in every order leave the controller consistent with the platform`() {
        for (seed in 0 until 60) {
            val rnd = Random(seed)
            val cancelsAllowed: Boolean = seed % 2 == 0
            runTest {
                val port = ChaosIosAuthorizationPort().apply { hold.value = rnd.nextBoolean() }
                val controller: PermissionController = controller(port)
                val requests: MutableList<Job> = mutableListOf()
                val cancelled: MutableSet<Job> = mutableSetOf()
                val observers: MutableList<Pair<Permission, Pair<Job, MutableList<PermissionStatus>>>> = mutableListOf()
                val failures: MutableList<Throwable> = mutableListOf()

                fun track(job: Job) {
                    requests += job
                }

                repeat(70) { step ->
                    when (rnd.nextInt(12)) {
                        0, 1 -> {
                            val permission: Permission = permissions.random(rnd)
                            track(launch { runCatching { controller.request(permission) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) failures += it } })
                        }
                        2 -> {
                            val batch: List<Permission> = List(rnd.nextInt(1, 5)) { permissions.random(rnd) }
                            track(launch { runCatching { controller.request(batch) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) failures += it } })
                        }
                        3 -> {
                            val permission: Permission = permissions.random(rnd)
                            launch {
                                runCatching { controller.check(permission) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) failures += it }
                            }
                        }
                        4 -> {
                            val prompts: List<HeldPrompt> = port.heldPrompts.value
                            if (prompts.isNotEmpty()) prompts.random(rnd).answer(rnd.nextBoolean())
                            if (port.waitingGates > 0) port.openGates(rnd.nextBoolean())
                        }
                        5 -> if (cancelsAllowed && requests.isNotEmpty()) {
                            val victim: Job = requests.random(rnd)
                            cancelled += victim
                            victim.cancel()
                        }
                        6 -> port.setState(permissions.random(rnd), rnd.nextInt(3))
                        7 -> port.activate()
                        8 -> if (observers.size < 6 && rnd.nextBoolean()) {
                            val permission: Permission = permissions.random(rnd)
                            val seen: MutableList<PermissionStatus> = mutableListOf()
                            val job: Job = launch(start = CoroutineStart.UNDISPATCHED) {
                                runCatching { controller.observe(permission).collect { seen += it } }
                                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) failures += it }
                            }
                            observers += permission to (job to seen)
                        } else if (observers.isNotEmpty()) {
                            observers.removeAt(rnd.nextInt(observers.size)).second.first.cancel()
                        }
                        9 -> controller.openSettings(permissions.random(rnd))
                        10 -> {
                            val permission: Permission = permissions.random(rnd)
                            port.locationServicesOn.value = rnd.nextBoolean()
                            port.bluetoothPower.value =
                                if (rnd.nextBoolean()) CBManagerStatePoweredOn else CBManagerStatePoweredOff
                            launch {
                                runCatching {
                                    val answer: PermissionAvailability = controller.availability(permission)
                                    assertEquals(port.expectedAvailability(permission), answer, "$permission")
                                }.onFailure { if (it !is kotlinx.coroutines.CancellationException) failures += it }
                            }
                        }
                        else -> port.hold.value = rnd.nextBoolean()
                    }
                    runCurrent()
                    assertTrue(failures.isEmpty(), "seed $seed step $step: ${failures.firstOrNull()}")
                }

                // Settle: no more holding, every waiting prompt and gate answered, until every caller is done.
                port.hold.value = false
                var rounds = 0
                while (requests.any { it.isActive } && rounds++ < 400) {
                    port.heldPrompts.value.forEach { it.answer(true) }
                    port.heldPrompts.value = emptyList()
                    port.openGates(true)
                    runCurrent()
                }
                assertTrue(requests.none { it.isActive }, "seed $seed: callers still waiting after the prompts were answered")
                assertTrue(failures.isEmpty(), "seed $seed: $failures")
                if (!cancelsAllowed) assertTrue(port.maxInFlight.value <= 1, "seed $seed: ${port.maxInFlight.value} prompts at once")

                // The controller agrees with the platform, and observers catch up at the next activation.
                port.activate()
                runCurrent()
                permissions.forEach { permission ->
                    assertEquals(port.expectedStatus(permission), controller.check(permission), "seed $seed $permission")
                    assertEquals(port.expectedAvailability(permission), controller.availability(permission), "seed $seed $permission")
                }
                observers.forEach { (permission, tracked) ->
                    if (tracked.first.isActive) {
                        assertEquals(
                            port.expectedStatus(permission),
                            tracked.second.last(),
                            "seed $seed: observer of $permission after the last activation",
                        )
                    }
                }
                // The queue is free: one more request is served.
                port.setState(CommonPermission.Camera, 0)
                port.autoGrant.value = true
                assertEquals(PermissionStatus.Granted, controller.request(CommonPermission.Camera), "seed $seed final request")
                observers.forEach { it.second.first.cancel() }
                runCurrent()
                assertEquals(0, port.liveListeners, "seed $seed: listeners left")
                assertEquals(port.registered.value, port.unregistered.value, "seed $seed: registrations")
            }
        }
    }
}
