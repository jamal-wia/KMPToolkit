package io.github.jamal_wia.kmptoolkit.location.testing

import io.github.jamal_wia.kmptoolkit.location.GeoCoordinates
import io.github.jamal_wia.kmptoolkit.location.ScreenRotation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 1 of group loc-jvm-fakes (BREAKER-REVIEW.md, D-23): [FakeHeadingProvider] validation
 * boundaries (PLAN 3.1 `observeHeading`: throws when negative or non-finite, nothing else), the
 * recorders keeping the exact values, and re-entrant use from inside a collector.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeHeadingProviderBreakerR1Test {

    @Test
    fun `every negative or non finite minChangeDegrees throws from the call and registers nothing`() {
        val provider = FakeHeadingProvider()
        val rejected: List<Double> = listOf(
            Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
            -Double.MIN_VALUE, -1e-300, -1.0, -360.0, -Double.MAX_VALUE,
        )
        for (value in rejected) {
            assertFailsWith<IllegalArgumentException>("minChangeDegrees=$value") { provider.observeHeading(minChangeDegrees = value) }
            assertFailsWith<IllegalArgumentException>("minChangeDegrees=$value without a compass") {
                FakeHeadingProvider(isAvailable = false).observeHeading(minChangeDegrees = value)
            }
        }
        assertEquals(0, provider.activeObservers.value)
        assertTrue(provider.activeFilters.isEmpty())
    }

    @Test
    fun `every non negative finite minChangeDegrees is accepted and recorded bit exact`() = runTest(UnconfinedTestDispatcher()) {
        val provider = FakeHeadingProvider()
        // -0.0 is not negative (IEEE: -0.0 >= 0.0); > 360 is not forbidden by the contract.
        val accepted: List<Double> = listOf(-0.0, 0.0, Double.MIN_VALUE, 1e-300, 359.999999, 360.0, 720.0, Double.MAX_VALUE)
        val rotations: List<ScreenRotation> = ScreenRotation.entries
        val places: List<GeoCoordinates?> = listOf(null, GeoCoordinates(90.0, 180.0), GeoCoordinates(-90.0, -180.0), GeoCoordinates(-0.0, -0.0))
        val jobs: List<Job> = accepted.mapIndexed { index, value ->
            backgroundScope.launch {
                provider.observeHeading(value, places[index % places.size], rotations[index % rotations.size]).collect { }
            }
        }
        assertEquals(accepted.size, provider.activeObservers.value)
        assertEquals(accepted, provider.activeFilters, "the filter values must be recorded exactly (the sign of -0.0 included)")
        assertEquals(accepted.indices.map { places[it % places.size] }, provider.activeDeclinationAt)
        assertEquals(accepted.indices.map { rotations[it % rotations.size] }, provider.activeScreenRotations)
        jobs.forEach { it.cancelAndJoin() }
        assertEquals(0, provider.activeObservers.value)
        assertTrue(provider.activeFilters.isEmpty() && provider.activeDeclinationAt.isEmpty() && provider.activeScreenRotations.isEmpty())
    }

    @Test
    fun `the fake can be driven from inside its own collector`() = runTest(UnconfinedTestDispatcher()) {
        val provider = FakeHeadingProvider()
        val inner: MutableList<String> = mutableListOf()
        val job: Job = backgroundScope.launch {
            provider.observeHeading(minChangeDegrees = 2.0).collect { heading ->
                inner += "observers=${provider.activeObservers.value} filters=${provider.activeFilters}"
                assertEquals(heading, provider.observeHeading(minChangeDegrees = 3.0).first(), "a nested collection replays the latest heading")
                if (heading.magneticDegrees < 10.0) provider.emit(heading(heading.magneticDegrees + 1.0))
            }
        }
        provider.emit(heading(5.0))

        assertTrue(job.isActive)
        assertEquals(List(6) { "observers=1 filters=[2.0]" }, inner, "5..10: each delivered once, nested collections released")
        job.cancelAndJoin()
        assertEquals(0, provider.activeObservers.value)
    }
}
