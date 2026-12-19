package io.github.jamal_wia.kmptoolkit.logging.overlay

import io.github.jamal_wia.kmptoolkit.logging.LogLevel
import kotlin.test.Test
import kotlin.test.assertEquals

/** A message of a megabyte against a small bound. */
class LogOverlayStateHugeMessageTest {

    @Test
    fun `a single record with a huge message is retained as given and does not break the bound`() {
        val state = LogOverlayState(maxRecords = 2)
        repeat(5) { state.record(LogLevel.INFO, "T", "x".repeat(1_000_000)) }
        assertEquals(2, state.records.value.size)
        assertEquals(listOf(4L, 5L), state.records.value.map { it.id })
    }
}
