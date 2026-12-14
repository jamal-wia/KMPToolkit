@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import javax.sound.sampled.LineUnavailableException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class JavaSoundHostTest {

    private val microphone = DesktopDevice("mic", "mic", isInput = true, isOutput = false)
    private val speaker = DesktopDevice("out", "out", isInput = false, isOutput = true)

    private fun TestScope.host(catalog: FakeLineCatalog): JavaSoundHost =
        JavaSoundHost(catalog, backgroundScope, pollInterval = 2.seconds)

    @Test
    fun `a capture line holds a second and a playback line a few blocks`() {
        val format = DesktopStreamFormat(48_000, 2, DesktopSampleFormat.INT24)

        assertEquals(288_000, lineBufferBytes(format, 960, capture = true, maximum = 0))
        assertEquals(23_040, lineBufferBytes(format, 960, capture = false, maximum = 0))
        // The line's limit, in whole frames.
        assertEquals(9_996, lineBufferBytes(format, 960, capture = true, maximum = 10_000))
    }

    @Test
    fun `only a line that says it is taken is busy`() {
        assertEquals(DesktopAudioError.BUSY, lineFailure(LineUnavailableException("Device or resource busy")))
        assertEquals(DesktopAudioError.BUSY, lineFailure(LineUnavailableException("line already in use")))
        assertEquals(DesktopAudioError.FAILED, lineFailure(LineUnavailableException("line not supported")))
        assertEquals(DesktopAudioError.FAILED, lineFailure(LineUnavailableException()))
    }

    @Test
    fun `a capture takes the widest integer format the line has`() = runTest {
        val catalog = FakeLineCatalog(
            rejected = mapOf(
                DesktopSampleFormat.FLOAT32 to DesktopAudioError.UNSUPPORTED_FORMAT,
                DesktopSampleFormat.INT32 to DesktopAudioError.FAILED,
            ),
        )
        val host: JavaSoundHost = host(catalog)
        val request = DesktopStreamRequest(DesktopStreamFormat(48_000, 1, DesktopSampleFormat.FLOAT32))

        assertEquals(DesktopSampleFormat.INT24, host.openCapture(request, RecordingSink()).format.sampleFormat)
        assertEquals(DesktopSampleFormat.INT16, host.openRender(request, SilentSource).format.sampleFormat)
    }

    @Test
    fun addedAndRemovedDevicesProduceOneUpdateEach() = runTest {
        val catalog = FakeLineCatalog(current = listOf(microphone))
        val host: JavaSoundHost = host(catalog)
        val seen: MutableList<List<DesktopDevice>> = mutableListOf()
        val collector: Job = launch { host.devices.toList(seen) }
        runCurrent()

        catalog.current = listOf(microphone, speaker)
        advanceTimeBy(2.seconds)
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()
        catalog.current = listOf(speaker)
        advanceTimeBy(2.seconds)
        runCurrent()

        assertEquals(listOf(listOf(microphone), listOf(microphone, speaker), listOf(speaker)), seen)
        collector.cancel()
    }

    @Test
    fun devicesAreNotPolledWhileNobodyCollects() = runTest {
        val catalog = FakeLineCatalog()
        val host: JavaSoundHost = host(catalog)
        advanceTimeBy(60.seconds)
        assertEquals(1, catalog.looks)

        val collector: Job = launch { host.devices.collect {} }
        advanceTimeBy(5.seconds)
        collector.cancel()
        runCurrent()
        val looksAtStop: Int = catalog.looks
        advanceTimeBy(60.seconds)

        assertEquals(looksAtStop, catalog.looks)
    }

    @Test
    fun floatIsOpenedWhenTheDeviceHasItAndAnIntegerFormatOtherwise() = runTest {
        val catalog = FakeLineCatalog()
        val host: JavaSoundHost = host(catalog)
        val request = DesktopStreamRequest(DesktopStreamFormat(48_000, 1, DesktopSampleFormat.FLOAT32))

        assertEquals(DesktopSampleFormat.FLOAT32, host.openCapture(request, RecordingSink()).format.sampleFormat)
        catalog.rejected = mapOf(DesktopSampleFormat.FLOAT32 to DesktopAudioError.UNSUPPORTED_FORMAT)
        assertEquals(DesktopSampleFormat.INT32, host.openCapture(request, RecordingSink()).format.sampleFormat)
        assertEquals(DesktopSampleFormat.INT16, host.openRender(request, SilentSource).format.sampleFormat)
    }

    @Test
    fun aBusyDeviceIsNotRetriedAsSixteenBit() = runTest {
        val catalog = FakeLineCatalog(rejected = mapOf(DesktopSampleFormat.FLOAT32 to DesktopAudioError.BUSY))
        val request = DesktopStreamRequest(DesktopStreamFormat(48_000, 1, DesktopSampleFormat.FLOAT32))

        val error: DesktopAudioException =
            assertFailsWith<DesktopAudioException> { host(catalog).openCapture(request, RecordingSink()) }

        assertEquals(DesktopAudioError.BUSY, error.error)
    }

    @Test
    fun deviceAudioNeedsTheNativeHost() = runTest {
        val request = DesktopStreamRequest(DesktopStreamFormat(48_000, 2, DesktopSampleFormat.INT16))

        val error: DesktopAudioException = assertFailsWith<DesktopAudioException> {
            host(FakeLineCatalog()).openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request, RecordingSink())
        }

        assertEquals(DesktopAudioError.UNSUPPORTED_RUNTIME, error.error)
    }

    private object SilentSource : DesktopRenderSource {
        override fun read(buffer: FloatArray, frames: Int): Int = 0

        override fun onError(error: DesktopAudioException) = Unit
    }
}
