package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Preferences : StereoPreferences {
    override var polarPattern: String? = "omni"
    override var dataSource: Any? = null
    override var orientation: Long = 0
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

    fun values(): List<Any?> = listOf(polarPattern, dataSource, orientation)
}

private class Channels : ChannelPreferences {
    override var preferredChannels: Long = 0
    override var maximumChannels: Long = 2

    override fun setChannels(channels: Long) {
        preferredChannels = channels
    }
}

class IosStereoTest {

    private val preferences = Preferences()

    @Test
    fun undo_putsBackEveryPreferenceTheStereoRequestChanged() {
        preferences.dataSource = "bottom"
        preferences.orientation = 3
        val before: List<Any?> = preferences.values()
        val change = StereoChange(preferences)

        assertTrue(change.apply(stereoPattern = "stereo", source = "front", portrait = 1))
        assertEquals(listOf<Any?>("stereo", "front", 1L), preferences.values())

        change.undo()
        assertEquals(before, preferences.values())
    }

    @Test
    fun aChannelCountNeverAsked_isNotPutBackAsMono() {
        val channels = Channels()
        val change = ChannelChange(channels)
        change.prefer(1, beyondMaximum = false)

        change.undo()

        assertEquals(2L, channels.preferredChannels)
    }

    @Test
    fun theAppsChannelCount_isPutBack() {
        val channels = Channels()
        channels.preferredChannels = 1
        val change = ChannelChange(channels)
        change.prefer(2, beyondMaximum = false)
        assertEquals(2L, channels.preferredChannels)

        change.undo()

        assertEquals(1L, channels.preferredChannels)
    }

    @Test
    fun theRequest_isHeldToTheRoutesMaximum_exceptRightAfterAskingForStereo() {
        val channels = Channels()
        channels.maximumChannels = 1
        val change = ChannelChange(channels)

        change.prefer(2, beyondMaximum = false)
        assertEquals(1L, channels.preferredChannels)

        change.prefer(2, beyondMaximum = true)
        assertEquals(2L, channels.preferredChannels)
    }

    @Test
    fun aRefusedPattern_changesNothing() {
        preferences.refusePattern = true
        val before: List<Any?> = preferences.values()

        assertFalse(StereoChange(preferences).apply(stereoPattern = "stereo", source = "front", portrait = 1))

        assertEquals(before, preferences.values())
    }
}
