package io.github.jamal_wia.kmptoolkit.uploader.testing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * The documented cost of the recorded logs: recording a call copies nothing, and neither do the size and the last element of
 * a log; only reading an earlier element copies it. Read from the list itself, so no run is timed.
 */
class FakeUploaderLogCopyTest {

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun copied(log: List<String>): Boolean = (field(log, "materialized") as Lazy<*>).isInitialized()

    @Test
    fun `recording and reading the size and the last element copy nothing`() = runTest {
        val uploader = FakeUploader()
        uploader.cancel("a")
        val first: List<String> = uploader.cancelled
        uploader.cancel("b")
        val second: List<String> = uploader.cancelled

        assertSame(field(first, "chain"), field(field(second, "chain")!!, "tail"), "an append must keep the earlier log, not copy it")
        assertEquals(2, second.size)
        assertEquals("b", second.last())
        assertFalse(copied(second), "size and last() copied the log")
        assertEquals("a", second.first())
        assertTrue(copied(second), "control: an earlier element is read from the copy")
    }
}
