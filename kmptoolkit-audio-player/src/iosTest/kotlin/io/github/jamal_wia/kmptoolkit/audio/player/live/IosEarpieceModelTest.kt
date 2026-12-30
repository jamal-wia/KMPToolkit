package io.github.jamal_wia.kmptoolkit.audio.player.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosEarpieceModelTest {

    @Test
    fun onlyAnIPhoneHasAnEarpiece() {
        assertEquals(true, modelHasEarpiece("iPhone16,1"))
        for (model in listOf("iPad14,1", "iPod9,1", "arm64", "")) {
            assertEquals(false, modelHasEarpiece(model), model)
        }
    }

    // A simulator or a device: either way the model is one of Apple\x27s identifiers, never the bare CPU name.
    @Test
    fun theModelIsReadOffTheMainThreadAsAnIdentifier() {
        val model: String = hardwareModel()

        assertTrue(model.startsWith("iP"), model)
    }
}
