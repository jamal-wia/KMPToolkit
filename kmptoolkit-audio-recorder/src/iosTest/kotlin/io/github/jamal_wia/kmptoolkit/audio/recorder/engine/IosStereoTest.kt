package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Preferences : StereoPreferences {
    override var polarPattern: String? = "omni"
    override var dataSource: Any? = null
    override var orientation: Long = 0
    override var channels: Long = 0
    var refusePattern: Boolean = false

    override fun setPolarPattern(pattern: String?): Boolean {
        if (refusePattern) return false
        polarPattern = pattern
        return true
    }

    override fun setDataSource(source: Any?) {
        dataSource = source
    }

    override fun setOrientation(orientation: Long) {
        this.orientation = orientation
    }

    override fun setChannels(channels: Long) {
        this.channels = channels
    }

    fun values(): List<Any?> = listOf(polarPattern, dataSource, orientation, channels)
}

class IosStereoTest {

    private val preferences = Preferences()

    @Test
    fun undo_putsBackEveryPreferenceTheStereoRequestChanged() {
        preferences.dataSource = "bottom"
        preferences.orientation = 3
        preferences.channels = 1
        val before: List<Any?> = preferences.values()
        val change = StereoChange(preferences)

        assertTrue(change.apply(stereoPattern = "stereo", source = "front", portrait = 1))
        assertEquals(listOf<Any?>("stereo", "front", 1L, 2L), preferences.values())

        change.undo()
        assertEquals(before, preferences.values())
    }

    @Test
    fun aChannelCountNeverAsked_isPutBackToOne() {
        val change = StereoChange(preferences)
        change.apply(stereoPattern = "stereo", source = "front", portrait = 1)

        change.undo()

        assertEquals(1L, preferences.channels)
    }

    @Test
    fun aRefusedPattern_changesNothing() {
        preferences.refusePattern = true
        val before: List<Any?> = preferences.values()

        assertFalse(StereoChange(preferences).apply(stereoPattern = "stereo", source = "front", portrait = 1))

        assertEquals(before, preferences.values())
    }
}
