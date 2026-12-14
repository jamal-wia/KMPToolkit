@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopMonitorTest {

    private val host = FakeDesktopAudioHost()
    private val monitor = DesktopMonitor(host)
    private val format = PcmFormat(16_000, 1, SampleFormat.FLOAT32)
    private val speakers = Monitoring(gain = 2f, requireHeadphones = false)

    private fun read(frames: Int): Pair<Int, List<Float>> {
        val buffer = FloatArray(frames)
        val count = host.renders.single().source.read(buffer, frames)
        return count to buffer.take(count)
    }

    @Test
    fun `headphones cannot be told apart so requiring them is refused`() {
        val refusal = Support.No(Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME))

        assertEquals(refusal, monitor.support(Monitoring(), format))
        assertEquals(refusal, monitor.start(Monitoring(), format))
        assertTrue(host.renders.isEmpty())
    }

    @Test
    fun `written sound is played with the gain and clamped`() {
        assertEquals(Support.Supported, monitor.start(speakers, format))
        assertTrue(host.renders.single().running)

        monitor.write(floatArrayOf(9f, 0.25f, 0.75f, -0.75f), 1, 3)
        monitor.write(floatArrayOf(0.125f), 0, 1)

        assertEquals(listOf(0.5f, 1f), read(2).second)
        assertContentEquals(listOf(-1f, 0.25f), read(8).second)
        assertEquals(0, read(8).first)
    }

    @Test
    fun `a late output loses the oldest blocks`() {
        monitor.start(Monitoring(requireHeadphones = false), format)

        for (i in 0..MONITOR_QUEUE_BLOCKS) monitor.write(floatArrayOf(i / 10f), 0, 1)

        assertContentEquals((1..MONITOR_QUEUE_BLOCKS).map { it / 10f }, read(16).second)
    }

    @Test
    fun `an output that cannot be opened is told apart and stop closes it`() {
        host.openFailure = DesktopAudioError.DEVICE_NOT_FOUND
        assertEquals(Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT)), monitor.start(speakers, format))
        host.openFailure = null
        monitor.start(speakers, format)

        monitor.stop()
        monitor.stop()
        monitor.write(floatArrayOf(1f), 0, 1)

        assertTrue(host.renders.single().closed)
    }
}
