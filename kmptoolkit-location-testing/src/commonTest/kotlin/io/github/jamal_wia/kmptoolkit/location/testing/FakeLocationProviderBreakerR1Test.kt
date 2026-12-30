package io.github.jamal_wia.kmptoolkit.location.testing

import io.github.jamal_wia.kmptoolkit.location.LocationReading
import io.github.jamal_wia.kmptoolkit.location.LocationUpdatesOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 1 of group loc-jvm-fakes (BREAKER-REVIEW.md, D-23): tests that try to break
 * [FakeLocationProvider] against its stated contract (PLAN 3.5, D8, D32, the class KDoc "its stream
 * ends exactly like the real providers'").
 *
 * Targets: a terminal reading lost to conflation (wrong terminal state) and re-entrant use from inside a
 * collector and from inside a released call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeLocationProviderBreakerR1Test {

    // ---- terminal reading vs conflation (PLAN D8 / D32 / 3.5 emit KDoc) --------------------------

    /**
     * A collector that has not yet taken the terminal reading when the test emits the next reading
     * (the everyday `runTest` shape: two emits with no yield between) must still end on the terminal
     * reading: a real provider never delivers anything after PERMISSION_MISSING or UNSUPPORTED to the
     * same collection, so the code under test must see the stream end.
     *
     * Mutation by reading: this is RED while the shared replay-1 DROP_OLDEST source lets the next
     * emit overwrite the terminal reading before the collector reads it.
     */
    @Test
    fun `a terminal reading followed at once by another emit still completes a live collector`() = runTest {
        for (terminal in listOf(permissionMissing, unsupported)) {
            val provider = FakeLocationProvider()
            val seen: MutableList<LocationReading> = mutableListOf()
            val job: Job = backgroundScope.launch { provider.observeLocation().collect { seen += it } }
            runCurrent()
            assertEquals(listOf(noFix), seen, "terminal=$terminal control: the collector is live and took the seed")
            assertEquals(1, provider.activeObservers.value, "terminal=$terminal control")

            provider.emit(terminal)
            provider.emit(available(10.0, 20.0)) // e.g. the test "grants permission again" right away
            runCurrent()

            assertEquals(listOf(noFix, terminal), seen, "terminal=$terminal: the live collection must end on the terminal reading")
            assertTrue(job.isCompleted, "terminal=$terminal: the live collection must have completed")
            assertEquals(0, provider.activeObservers.value, "terminal=$terminal: and released")
            // The new reading still serves the next collection (re-initialisation after release).
            assertEquals(available(10.0, 20.0), provider.observeLocation().first(), "terminal=$terminal")
        }
    }

    /** The same rule for a collector that is busy in its own body when the terminal reading and a later one arrive. */
    @Test
    fun `a busy collector still ends on a terminal reading emitted while it was busy`() = runTest {
        val provider = FakeLocationProvider()
        val gate = CompletableDeferred<Unit>()
        val seen: MutableList<LocationReading> = mutableListOf()
        val job: Job = backgroundScope.launch {
            provider.observeLocation().collect {
                seen += it
                if (seen.size == 1) gate.await() // busy with the seed
            }
        }
        runCurrent()
        assertEquals(listOf(noFix), seen, "control: busy with the seed")

        provider.emit(available(1.0, 1.0))
        provider.emit(permissionMissing)
        provider.emit(available(2.0, 2.0))
        gate.complete(Unit)
        runCurrent()

        assertEquals(permissionMissing, seen.last(), "seen=$seen: the collection must end on the terminal reading")
        assertTrue(job.isCompleted, "seen=$seen")
        assertEquals(0, provider.activeObservers.value)
    }

    // ---- re-entrancy ----------------------------------------------------------------------------

    @Test
    fun `the fake can be driven from inside its own collector without deadlock or a wrong count`() = runTest(UnconfinedTestDispatcher()) {
        val provider = FakeLocationProvider()
        provider.currentLocationAnswer = available(5.0, 5.0)
        val inner: MutableList<String> = mutableListOf()
        val job: Job = backgroundScope.launch {
            provider.observeLocation(LocationUpdatesOptions(minUpdateDistanceMeters = 3.0)).collect { reading ->
                // Every public member, from inside the collection (the recorder lock must not be held here).
                inner += "observers=${provider.activeObservers.value} options=${provider.activeUpdatesOptions.size} answer=${provider.getCurrentLocation() == available(5.0, 5.0)}"
                assertEquals(reading, provider.observeLocation().first(), "a nested collection sees the same latest reading")
                if (reading == available(1.0, 1.0)) provider.emit(permissionMissing) // end my own stream from inside
            }
        }
        provider.emit(available(1.0, 1.0))

        assertTrue(job.isCompleted, "inner=$inner: the emit from inside the collector ended the stream")
        assertEquals(listOf("observers=1 options=1 answer=true", "observers=1 options=1 answer=true", "observers=1 options=1 answer=true"), inner)
        assertEquals(0, provider.activeObservers.value)
        assertTrue(provider.activeUpdatesOptions.isEmpty())
        assertEquals(3, provider.currentLocationCalls.size)
    }

    @Test
    fun `a released call that holds again from its own continuation holds only the calls made after it`() = runTest(UnconfinedTestDispatcher()) {
        val provider = FakeLocationProvider()
        val first: LocationReading = available(1.0, 1.0, timestamp = 1)
        val second: LocationReading = available(2.0, 2.0, timestamp = 2)
        provider.holdCurrentLocation()
        val again = CompletableDeferred<Deferred<LocationReading>>()

        val a = backgroundScope.async {
            val answer: LocationReading = provider.getCurrentLocation()
            provider.holdCurrentLocation() // re-entrant: from inside the release of the first hold
            again.complete(backgroundScope.async { provider.getCurrentLocation() })
            answer
        }
        val b = backgroundScope.async { provider.getCurrentLocation() }
        assertEquals(2, provider.pendingCurrentLocationCalls.value, "control: two held")

        provider.releaseCurrentLocation(first)

        assertEquals(first, a.await())
        assertEquals(first, b.await(), "a call held under the first hold must get the first release, not be caught by the new hold")
        val c: Deferred<LocationReading> = again.await()
        assertEquals(1, provider.pendingCurrentLocationCalls.value, "only the call made after the re-hold is held")
        provider.releaseCurrentLocation(second)
        assertEquals(second, c.await())
        assertEquals(0, provider.pendingCurrentLocationCalls.value)
    }
}
