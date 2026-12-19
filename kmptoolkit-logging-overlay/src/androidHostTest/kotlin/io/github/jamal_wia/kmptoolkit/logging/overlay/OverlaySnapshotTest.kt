package io.github.jamal_wia.kmptoolkit.logging.overlay

import kotlin.test.Test
import kotlin.test.assertEquals

/** A list of records read from the state is a snapshot. */
class OverlaySnapshotTest {

    @Test
    fun `records taken as a snapshot are never changed by later writes`() {
        val state = LogOverlayState(maxRecords = 5)
        repeat(5) { state.record(io.github.jamal_wia.kmptoolkit.logging.LogLevel.INFO, "t", "$it") }
        val snapshot = state.records.value
        val ids = snapshot.map { it.id }
        repeat(50) { state.record(io.github.jamal_wia.kmptoolkit.logging.LogLevel.INFO, "t", "later $it") }
        state.clear()
        assertEquals(ids, snapshot.map { it.id })
        assertEquals(5, snapshot.size)
    }
}
