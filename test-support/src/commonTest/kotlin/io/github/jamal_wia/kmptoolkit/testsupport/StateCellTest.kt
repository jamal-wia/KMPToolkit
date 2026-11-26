package io.github.jamal_wia.kmptoolkit.testsupport

import kotlin.test.Test
import kotlin.test.assertEquals

class StateCellTest {

    private var flag: Boolean by stateCell(true)
    private var label: String? by stateCell<String?>(null)

    @Test
    fun `reads the initial value`() {
        assertEquals(true, flag)
        assertEquals(null, label)
    }

    @Test
    fun `a write is visible to the next read`() {
        flag = false
        label = "x"
        assertEquals(false, flag)
        assertEquals("x", label)
    }

    @Test
    fun `two delegates do not share a cell`() {
        val first: StateCellTest = StateCellTest()
        val second: StateCellTest = StateCellTest()
        first.flag = false
        assertEquals(true, second.flag)
    }
}
