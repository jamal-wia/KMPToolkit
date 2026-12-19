package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ConnectedHeadsetSelectionTest {

    @Test
    fun `the default priority is wired then usb then bluetooth`() {
        assertEquals(
            listOf(HeadsetKind.WIRED, HeadsetKind.USB, HeadsetKind.BLUETOOTH),
            InputSelection.ConnectedHeadset().priority,
        )
    }

    @Test
    fun `an empty or repeated priority is refused`() {
        assertFailsWith<IllegalArgumentException> { InputSelection.ConnectedHeadset(emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            InputSelection.ConnectedHeadset(listOf(HeadsetKind.USB, HeadsetKind.USB))
        }
    }

    @Test
    fun `equality and text follow the priority and the quality`() {
        val order: MutableList<HeadsetKind> = mutableListOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED)
        val selection = InputSelection.ConnectedHeadset(order)
        order.clear()

        assertEquals(InputSelection.ConnectedHeadset(listOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED)), selection)
        assertEquals(selection.hashCode(), InputSelection.ConnectedHeadset(selection.priority).hashCode())
        assertNotEquals(InputSelection.ConnectedHeadset(listOf(HeadsetKind.WIRED, HeadsetKind.BLUETOOTH)), selection)
        assertNotEquals(InputSelection.ConnectedHeadset(selection.priority, preferHighQuality = false), selection)
        val staying = InputSelection.ConnectedHeadset(selection.priority, switching = HeadsetSwitching.STAY_WITH_CURRENT)
        assertNotEquals(staying, selection)
        val avoiding = InputSelection.ConnectedHeadset(selection.priority, callMode = BluetoothCallMode.AVOID)
        assertNotEquals(avoiding, selection)
        assertNotEquals(
            InputSelection.BluetoothHeadset(callMode = BluetoothCallMode.AVOID),
            InputSelection.BluetoothHeadset(),
        )
        assertEquals(
            "InputSelection.ConnectedHeadset(priority=[BLUETOOTH, WIRED], preferHighQuality=true, switching=TO_PREFERRED, callMode=HOLD)",
            selection.toString(),
        )
    }
}
