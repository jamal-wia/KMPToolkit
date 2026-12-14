@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_set_format
import io.github.jamal_wia.kmptoolkit.core.audio.objc.tap.kmpt_ring_write
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import platform.CoreAudioTypes.AudioBufferList

class AppAudioBusTest {

    private val rings: MutableList<TapRing> = mutableListOf()

    @AfterTest
    fun retire() {
        rings.forEach(AppAudioBus::retire)
    }

    private fun ring(capacity: Int, channels: Int = 1): TapRing {
        val ring = checkNotNull(TapRing.create(capacity))
        kmpt_ring_set_format(ring.handle, 44_100, channels, 1, 1)
        AppAudioBus.register(ring)
        rings += ring
        return ring
    }

    /** What the tap does with one planar mono buffer. */
    private fun TapRing.play(vararg values: Float) = memScoped {
        val data = allocArray<FloatVar>(values.size)
        values.forEachIndexed { index, value -> data[index] = value }
        val list: AudioBufferList = alloc()
        list.mNumberBuffers = 1u
        list.mBuffers[0].mData = data
        kmpt_ring_write(handle, list.ptr, values.size.toLong())
    }

    private fun AppAudioSubscription.heard(): List<List<Float>> {
        val heard = mutableListOf<List<Float>>()
        drain { _, audio -> heard += audio.samples.toList() }
        return heard
    }

    @Test
    fun aSubscriberTakesWhatWasPlayedSinceItsLastDrain() {
        val ring = ring(capacity = 4)
        ring.play(0.5f)
        val subscription = AppAudioBus.subscribe()
        // Played before the subscription: not its audio.
        assertEquals(emptyList(), subscription.heard())

        ring.play(0.25f, -0.5f)
        assertEquals(listOf(listOf(0.25f, -0.5f)), subscription.heard())
        // Around the end of the ring.
        ring.play(0.125f, 0.25f, 0.375f)
        assertEquals(listOf(listOf(0.125f, 0.25f, 0.375f)), subscription.heard())
        subscription.close()
    }

    @Test
    fun aBufferThatDoesNotFitIsDroppedWhole() {
        val ring = ring(capacity = 4)
        val subscription = AppAudioBus.subscribe()
        ring.play(0.1f, 0.2f, 0.3f)
        ring.play(0.4f, 0.5f)

        assertEquals(listOf(listOf(0.1f, 0.2f, 0.3f)), subscription.heard())
        ring.play(0.4f, 0.5f)
        assertEquals(listOf(listOf(0.4f, 0.5f)), subscription.heard())
        subscription.close()
    }

    @Test
    fun aNewFormat_dropsWhatWasNotReadOfTheOldOne_andFreesItsRoom() {
        val ring = ring(capacity = 4)
        val subscription = AppAudioBus.subscribe()
        ring.play(0.1f, 0.2f, 0.3f, 0.4f)

        kmpt_ring_set_format(ring.handle, 48_000, 1, 1, 1)

        assertEquals(emptyList(), subscription.heard())
        ring.play(0.5f, 0.6f, 0.7f, 0.8f)
        assertEquals(listOf(listOf(0.5f, 0.6f, 0.7f, 0.8f)), subscription.heard())
        subscription.close()
    }

    @Test
    fun planarTapBuffers_areReadAsInterleavedFrames() = memScoped {
        val ring = ring(capacity = 8, channels = 2)
        val subscription = AppAudioBus.subscribe()
        val left = allocArray<FloatVar>(1)
        val right = allocArray<FloatVar>(1)
        left[0] = 0.25f
        right[0] = -0.5f
        val list = alloc<AudioBufferList>()
        // One buffer only for two channels: nothing to take.
        list.mNumberBuffers = 1u
        list.mBuffers[0].mData = left
        kmpt_ring_write(ring.handle, list.ptr, 1L)

        assertEquals(emptyList(), subscription.heard())
        subscription.close()
    }
}
