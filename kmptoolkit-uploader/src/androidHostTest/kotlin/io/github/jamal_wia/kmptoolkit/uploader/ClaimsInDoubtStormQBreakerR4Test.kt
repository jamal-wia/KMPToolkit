package io.github.jamal_wia.kmptoolkit.uploader

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.DisposableHandle

/**
 * Unit Q round 4 breaker (translation-equivalence, plan rows of `ClaimsInDoubt.wakes`): registrations, disposals and
 * announcements racing on real threads, with a distinct callback per registration so the test runs unchanged against
 * the pre-7.0.0 raw-lambda list (57be4132) and the 7.0.0 holders.
 *
 * Contract (KDoc of `ClaimsInDoubt.onRelease`): a callback is called for every announcement until its handle is
 * disposed; a handle removes exactly its own registration; `wakeCount` is the number of live registrations. After the
 * storm: every registration that was never disposed is still counted and is called exactly once by one further
 * announcement; every disposed one is neither counted nor called by it.
 */
class ClaimsInDoubtStormQBreakerR4Test {

    private class Probe(val id: Int) {
        val calls: AtomicInteger = AtomicInteger(0)
        val callback: () -> Unit = { calls.incrementAndGet() }
        var handle: DisposableHandle? = null
        var disposed: Boolean = false
    }

    @Test
    fun registrationsDisposalsAndAnnouncementsRacingLeaveExactlyTheLiveOnesRegistered() {
        val seed = 20_261_127L
        val workers = 6
        val perWorker = 300
        val baseline: Int = ClaimsInDoubt.wakeCount
        val probes: CopyOnWriteArrayList<Probe> = CopyOnWriteArrayList()
        val start = CountDownLatch(1)
        val announcing = java.util.concurrent.atomic.AtomicBoolean(true)
        val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()

        val announcer: Thread = thread(name = "q4-announce") {
            start.await()
            try {
                while (announcing.get()) ClaimsInDoubt.announceRelease()
            } catch (t: Throwable) {
                failures += t
            }
        }
        val threads: List<Thread> = (0 until workers).map { worker: Int ->
            thread(name = "q4-worker-$worker") {
                val random = Random(seed + worker)
                start.await()
                try {
                    repeat(perWorker) { round: Int ->
                        val probe = Probe(worker * perWorker + round)
                        probes += probe
                        probe.handle = ClaimsInDoubt.onRelease(probe.callback)
                        if (random.nextInt(3) == 0) {
                            probe.handle!!.dispose()
                            if (random.nextBoolean()) probe.handle!!.dispose() // twice: still its own registration only
                            probe.disposed = true
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(HANG_BOUND_MS) }
        announcing.set(false)
        announcer.join(HANG_BOUND_MS)
        assertTrue(threads.all { it.state == Thread.State.TERMINATED } && announcer.state == Thread.State.TERMINATED, "a thread hung (seed=$seed)")
        assertTrue(failures.isEmpty(), "seed=$seed: a thread failed: ${failures.firstOrNull()}")

        val live: List<Probe> = probes.filter { !it.disposed }
        val dead: List<Probe> = probes.filter { it.disposed }
        assertTrue(live.isNotEmpty() && dead.isNotEmpty(), "control: the seed produced both kinds (live=${live.size} dead=${dead.size})")
        assertEquals(baseline + live.size, ClaimsInDoubt.wakeCount, "seed=$seed: the registrations that were never disposed are counted")

        val liveBefore: Map<Int, Int> = live.associate { it.id to it.calls.get() }
        val deadBefore: Map<Int, Int> = dead.associate { it.id to it.calls.get() }
        ClaimsInDoubt.announceRelease()
        for (probe: Probe in live) {
            assertEquals(liveBefore.getValue(probe.id) + 1, probe.calls.get(), "seed=$seed: live registration ${probe.id} is called once by one announcement")
        }
        for (probe: Probe in dead) {
            assertEquals(deadBefore.getValue(probe.id), probe.calls.get(), "seed=$seed: disposed registration ${probe.id} is not called")
        }
        live.forEach { it.handle!!.dispose() }
        assertEquals(baseline, ClaimsInDoubt.wakeCount, "seed=$seed: every registration is gone after its handle")
    }

    private companion object {
        const val HANG_BOUND_MS: Long = 30_000L
    }
}
