package io.github.jamal_wia.kmptoolkit.location.testing

import io.github.jamal_wia.kmptoolkit.location.CurrentLocationOptions
import io.github.jamal_wia.kmptoolkit.location.LocationAccuracy
import io.github.jamal_wia.kmptoolkit.location.LocationReading
import io.github.jamal_wia.kmptoolkit.location.LocationUnavailability
import io.github.jamal_wia.kmptoolkit.location.LocationUpdatesOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The fake is documented as safe to call from any thread: eight workers on real threads, every operation drawn from
 * `Random(seed * 1000 + worker)`, leave the counters and recorders exactly consistent with what was done. Every failure
 * message starts with `seed=`. The bounds are hang bounds only.
 */
class FakeThreadSafetyTest {

    private val workers = 8
    private val steps = 200

    private fun randomReading(rng: Random, worker: Int, step: Int): LocationReading = when (rng.nextInt(10)) {
        0 -> noFix
        1 -> serviceDisabled
        2 -> if (rng.nextBoolean()) permissionMissing else unsupported
        else -> available(rng.nextDouble(-90.0, 90.0), rng.nextDouble(-180.0, 180.0), timestamp = worker * 1_000_000L + step)
    }

    private class Done(val calls: Int, val prompts: Int, val settings: Int, val problems: List<String>)

    @Test
    fun `emits calls collectors prompts and setting changes from many threads leave every counter exact`() = runTest(timeout = 120.seconds) {
        val seed: Long = FAKE_TEST_SEED
        val provider = FakeLocationProvider()
        provider.currentLocationAnswer = available(1.0, 1.0)

        // Control: one long-lived collector exists for the whole storm and is released at the end.
        val resident = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { provider.observeLocation().collect { } }
        assertTrue(provider.activeObservers.value >= 1, "seed=$seed control: the resident collector is registered")

        val results: List<Done> = withContext(Dispatchers.Default) {
            withTimeout(100.seconds) {
                (0 until workers).map { worker ->
                    async {
                        val rng = Random(seed * 1000 + worker)
                        var calls = 0
                        var prompts = 0
                        var settings = 0
                        val problems: MutableList<String> = mutableListOf()
                        repeat(steps) { step ->
                            when (rng.nextInt(8)) {
                                0, 1 -> provider.emit(randomReading(rng, worker, step))
                                2 -> {
                                    calls++
                                    val answer: LocationReading = provider.getCurrentLocation(CurrentLocationOptions(accuracy = LocationAccuracy.entries[rng.nextInt(3)]))
                                    if (answer != available(1.0, 1.0)) problems += "seed=$seed worker=$worker step=$step: one-shot answered $answer"
                                }
                                3 -> {
                                    // A fresh collection sees a reading at once (it never hangs: the stream always
                                    // has a latest value) and releases itself when first() stops it.
                                    provider.observeLocation(LocationUpdatesOptions(minUpdateDistanceMeters = rng.nextInt(100).toDouble())).first()
                                }
                                4 -> {
                                    prompts++
                                    provider.promptToEnableService()
                                }
                                5 -> {
                                    settings++
                                    provider.openLocationSettings()
                                }
                                6 -> provider.locationEnabled = rng.nextBoolean()
                                else -> provider.isLocationEnabled()
                            }
                        }
                        Done(calls, prompts, settings, problems)
                    }
                }.awaitAll()
            }
        }

        val problems: List<String> = results.flatMap { it.problems }
        assertTrue(problems.isEmpty(), problems.take(5).joinToString("\n"))
        assertEquals(results.sumOf { it.calls }, provider.currentLocationCalls.size, "seed=$seed every one-shot call is recorded exactly once")
        assertEquals(results.sumOf { it.prompts }, provider.promptCount, "seed=$seed promptCount")
        assertEquals(results.sumOf { it.settings }, provider.openSettingsCount, "seed=$seed openSettingsCount")
        // The resident collector is the only one that can still be registered; a terminal reading of the storm may
        // have completed it (and released it) already, which is exactly what its job state tells.
        val residentLeft: Int = if (resident.isActive) 1 else 0
        assertEquals(residentLeft, provider.activeObservers.value, "seed=$seed only the resident collector can be left registered")
        assertEquals(residentLeft, provider.activeUpdatesOptions.size, "seed=$seed")
        assertEquals(0, provider.pendingCurrentLocationCalls.value, "seed=$seed nothing was held")

        // After the last publish every reader sees exactly that reading.
        val last: LocationReading = available(90.0, 180.0, timestamp = -1L)
        provider.emit(last)
        assertEquals(last, provider.observeLocation().first(), "seed=$seed")
        resident.cancelAndJoin()
        assertEquals(0, provider.activeObservers.value, "seed=$seed the resident collector is released")
        assertTrue(provider.activeUpdatesOptions.isEmpty(), "seed=$seed")
    }
}
