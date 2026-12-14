@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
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
    fun `a native host monitors on a wired output only and drops it when the output changes`() {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        val monitor = DesktopMonitor(native)
        fun output(kind: DesktopDeviceKind) =
            DesktopDevice("out", "out", isInput = false, isOutput = true, kind = kind, isDefaultOutput = true)
        native.devices.value = listOf(output(DesktopDeviceKind.BUILT_IN))
        assertEquals(Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT)), monitor.support(Monitoring(), format))
        native.devices.value = listOf(output(DesktopDeviceKind.BLUETOOTH))
        assertEquals(Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)), monitor.support(Monitoring(), format))

        native.devices.value = listOf(output(DesktopDeviceKind.WIRED))
        var lost = 0
        assertEquals(Support.Supported, monitor.start(Monitoring(), format) { lost++ })
        val source = native.renders.single().source
        source.onRouteChanged(output(DesktopDeviceKind.BUILT_IN))
        source.onRouteChanged(output(DesktopDeviceKind.BUILT_IN))
        monitor.write(floatArrayOf(0.5f), 0, 1)

        assertEquals(1, lost)
        // What is queued would be played aloud, into the microphone.
        assertEquals(0, source.read(FloatArray(1), 1))
    }

    @Test
    fun `writing a block does not enumerate the devices`() {
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_WINDOWS)
        native.devices.value = listOf(
            DesktopDevice(
                "out", "out", isInput = false, isOutput = true,
                kind = DesktopDeviceKind.WIRED, isDefaultOutput = true,
            ),
        )
        val monitor = DesktopMonitor(native)
        assertEquals(Support.Supported, monitor.start(Monitoring(), format))
        val reads: Int = native.deviceReads

        repeat(1_000) { monitor.write(floatArrayOf(0.5f), 0, 1) }

        assertEquals(reads, native.deviceReads)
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
