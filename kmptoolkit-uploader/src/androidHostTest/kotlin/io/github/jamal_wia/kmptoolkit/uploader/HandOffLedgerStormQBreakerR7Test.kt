package io.github.jamal_wia.kmptoolkit.uploader

import androidx.work.ExistingWorkPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * `UploadHandOffLedger` KDoc: a hand-off that arrives while a job is serving "is counted, and the job serves it before it
 * returns"; one after the last job finished serving "is enqueued with REPLACE". "Every change is one atomic
 * read-modify-write". Real threads race the serving job's close against hand-offs.
 */
class HandOffLedgerStormQBreakerR7Test {

    @Test
    fun `no hand-off racing the close of a serving job is lost`() = runBlocking {
        var replacements = 0
        var missed = 0
        for (round in 1..600) {
            val ledger = UploadHandOffLedger()
            val id = "item-${round % 3}"
            ledger.jobStarted(id)
            withTimeout(15.seconds) {
                val job = async(Dispatchers.Default) {
                    var closedAt: Long
                    while (true) {
                        val seen: Long = ledger.handOffsSeen(id)
                        val outcome: UploadHandOffLedger.Finish = ledger.finishServing(id, seen, stopped = false)
                        if (outcome == UploadHandOffLedger.Finish.FINISHED) {
                            closedAt = seen
                            break
                        }
                        missed++
                    }
                    closedAt
                }
                val handOffs = List(4) { async(Dispatchers.Default) { ledger.policyForHandOff(id, attempt = it) } }
                val closedAt: Long = job.await()
                val policies: List<ExistingWorkPolicy> = handOffs.awaitAll()
                val replaced: Int = policies.count { it == ExistingWorkPolicy.REPLACE }
                val counted: Long = ledger.entry(id)?.handOffs ?: 0L
                assertTrue(replaced <= 1, "round $round: $policies")
                // Counted hand-offs (before the close) were all seen by the closing iteration; after the one REPLACE
                // later hand-offs are counted for the still-active job again.
                if (replaced == 0) {
                    assertEquals(4L, closedAt, "round $round: a KEEP hand-off was not served before the job closed: $policies")
                } else {
                    assertEquals(3L, counted, "round $round: closedAt=$closedAt $policies")
                    assertTrue(closedAt <= 3L, "round $round")
                    replacements++
                }
                ledger.jobEnded(id)
                if (replaced == 0) {
                    assertEquals(ExistingWorkPolicy.REPLACE, ledger.policyForHandOff(id), "round $round: the finished mark")
                }
                assertNull(ledger.entry(id), "round $round: the entry outlived its job")
            }
        }
        assertTrue(replacements > 0, "control: some hand-off landed after a close")
    }
}
