@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import platform.CoreAudioTypes.AudioBufferList
import kotlinx.cinterop.set
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.get
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.alloc
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.CArrayPointer
import kotlin.test.assertEquals

class AppAudioBusTest {

    @Test
    fun audio_reachesEverySubscriberUntilItEndsItsSubscription() {
        val heard = mutableListOf<String>()
        val first = AppAudioBus.subscribe { _, audio -> heard += "first ${audio.frames}" }
        val second = AppAudioBus.subscribe { _, audio -> heard += "second ${audio.frames}" }

        AppAudioBus.deliver("player", AppAudioFrames(FloatArray(2), 2, 48_000, 1))
        first()
        AppAudioBus.deliver("player", AppAudioFrames(FloatArray(3), 3, 48_000, 1))
        second()
        AppAudioBus.deliver("player", AppAudioFrames(FloatArray(4), 4, 48_000, 1))

        assertEquals(listOf("first 2", "second 2", "second 3"), heard)
    }

    @Test
    fun planarTapBuffers_areReadAsInterleavedFrames() = memScoped {
        val samples: CArrayPointer<FloatVar> = allocArray(2)
        samples[0] = 0.25f
        samples[1] = -0.5f
        val list: AudioBufferList = alloc()
        list.mNumberBuffers = 1u
        list.mBuffers[0].mData = samples
        val context = TapContext().apply {
            sampleRate = 44_100
            channelCount = 1
        }

        val audio = checkNotNull(context.interleaved(list, 2))

        assertContentEquals(floatArrayOf(0.25f, -0.5f), audio.samples)
        assertEquals(44_100, audio.sampleRate)
    }
}
