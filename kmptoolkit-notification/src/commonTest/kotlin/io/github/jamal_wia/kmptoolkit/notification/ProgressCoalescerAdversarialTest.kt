package io.github.jamal_wia.kmptoolkit.notification

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** A frame nobody settles must not be kept for the life of the coalescer. */
class ProgressCoalescerAdversarialTest {

    @Test
    fun `a terminal frame abandoned without complete or rollback leaves nothing a later prune can miss`() {
        val time = TestTimeSource()
        val coalescer = ProgressCoalescer(bucketPercent = 10, minInterval = 500.milliseconds, timeSource = time)

        coalescer.prepare("done", progress = null)
        time += 11.minutes
        coalescer.prepare("later", progress = null)

        assertEquals(1, coalescer.latestCountForTest(), "the abandoned terminal frame's newest-serial entry survived the prune")
    }
}
