package io.github.jamal_wia.kmptoolkit.location

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenLauncher
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith

/** The fake plus a latch counted down by every registration, so the test knows when every call is registered. */
private class GateBackend(
    private val inner: FakeLocationBackend,
    expectedRegistrations: Int,
) : LocationBackend by inner {

    val registrationGate = CountDownLatch(expectedRegistrations)

    override fun requestUpdates(provider: String, request: UpdatesRequest, listener: LocationListener) {
        inner.requestUpdates(provider, request, listener)
        registrationGate.countDown()
    }
}

/**
 * Concurrent `getCurrentLocation` calls on real threads each take a fix delivered from other threads: every
 * call ends with a fix, nothing stays registered, and a late callback after the removal is harmless.
 * Real-thread waits are bounded by latch awaits and a [withTimeout] that is only a hang bound; nothing
 * sleeps or polls.
 */
@RunWith(AndroidJUnit4::class)
class GetCurrentLocationConcurrentCallsTest {

    private val gps: String = LocationManager.GPS_PROVIDER
    private val network: String = LocationManager.NETWORK_PROVIDER

    private fun providerOver(backend: LocationBackend): LocationProvider = AndroidLocationProvider(
        context = ApplicationProvider.getApplicationContext<Context>(),
        logger = NoopLogger,
        systemScreenLauncher = SystemScreenLauncher.SeparateTask,
        backend = backend,
    )

    @Test
    fun `concurrent calls each take a fix delivered from two threads and leave no listener`() = runBlocking {
        val inner = FakeLocationBackend()
        val gate = GateBackend(inner, expectedRegistrations = CALLS * 2)
        val provider: LocationProvider = providerOver(gate)
        withTimeout(HANG_BOUND_MILLIS) {
            val calls: List<Deferred<LocationReading>> = (1..CALLS).map {
                async(Dispatchers.Default) { provider.getCurrentLocation(CurrentLocationOptions(timeout = Duration.INFINITE)) }
            }
            assertTrue(gate.registrationGate.await(LATCH_SECONDS, TimeUnit.SECONDS), "every call must register both sources")
            assertEquals(CALLS * 2, inner.registeredCount, "control: every call is registered on both sources before any fix")
            val listeners: List<LocationListener> =
                inner.registered().map { registration: FakeLocationBackend.Registration -> registration.listener }
            val gpsFix: Location = inner.locationAt(gps, 10.0)
            val networkFix: Location = inner.locationAt(network, 20.0)

            listOf(
                async(Dispatchers.Default) { inner.deliver(gps, gpsFix) },
                async(Dispatchers.Default) { inner.deliver(network, networkFix) },
            ).awaitAll()
            val results: List<LocationReading> = calls.awaitAll()

            for (result: LocationReading in results) {
                val latitude: Double = assertNotNull(result.fixOrNull(), "every call must take a fix, got $result").coordinates.latitude
                assertTrue(latitude == 10.0 || latitude == 20.0, "a call answered a position nobody delivered: $latitude")
            }
            assertEquals(0, inner.registeredCount, "a single-shot listener is still registered")
            // A callback the platform had already queued when the listeners were removed must stay harmless.
            val late: Location = inner.locationAt(gps, 30.0)
            for (listener: LocationListener in listeners) listener.onLocationChanged(late)
            assertEquals(0, inner.registeredCount, "a late callback must not bring a registration back")
        }
    }

    private companion object {
        const val CALLS: Int = 3
        const val LATCH_SECONDS: Long = 30
        const val HANG_BOUND_MILLIS: Long = 60_000
    }
}
