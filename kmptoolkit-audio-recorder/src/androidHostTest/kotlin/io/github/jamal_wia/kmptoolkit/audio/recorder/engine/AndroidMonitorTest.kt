@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val STEREO: PcmFormat = PcmFormat(48_000, 2, SampleFormat.FLOAT32)

private class Outputs : DeviceCatalog {
    val present: MutableList<Int> = mutableListOf()
    val observers: MutableList<() -> Unit> = mutableListOf()

    override fun inputs(): List<PlatformDevice> = emptyList()

    override fun outputs(): List<PlatformDevice> =
        present.map { PlatformDevice(it, it, name = null, isSource = false, isSink = true) }

    override fun observe(onChange: () -> Unit): AutoCloseable {
        observers.add(onChange)
        return AutoCloseable { observers.remove(onChange) }
    }

    fun changed() = observers.toList().forEach { it() }
}

class AndroidMonitorTest {

    private val outputs = Outputs()
    private val written: MutableList<List<Float>> = mutableListOf()
    private var released = 0
    private var refuses = false
    private var whileWriting: () -> Unit = {}
    private val monitor = AndroidMonitor(
        tracks = {
            if (refuses) {
                null
            } else {
                object : MonitorTrack {
                    override fun write(samples: FloatArray, size: Int) {
                        whileWriting()
                        written.add(samples.copyOf(size).toList())
                    }

                    override fun release() {
                        released++
                    }
                }
            }
        },
        devices = outputs,
    )

    @Test
    fun `without headphones monitoring is refused unless the app allows the speaker`() {
        outputs.present.add(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        val answer = monitor.start(Monitoring(), STEREO)

        assertEquals(UnsupportedCode.HARDWARE_ABSENT, assertIs<Support.No>(answer).reason.code)
        assertEquals(Support.Supported, monitor.start(Monitoring(requireHeadphones = false), STEREO))
    }

    @Test
    fun `audio is scaled and clamped into the track`() {
        outputs.present.add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        monitor.start(Monitoring(gain = 2f), STEREO)

        monitor.write(floatArrayOf(9f, 0.25f, -0.75f), offset = 1, frames = 1)

        assertEquals(listOf(listOf(0.5f, -1f)), written)
        monitor.stop()
        monitor.stop()
        monitor.write(floatArrayOf(1f, 1f), 0, 1)
        assertEquals(1, released)
        assertEquals(1, written.size)
    }

    @Test
    fun `unplugging the headphones stops the monitor and reports it once`() {
        var lost = 0
        outputs.present.add(AudioDeviceInfo.TYPE_USB_HEADSET)
        monitor.start(Monitoring(), STEREO) { lost++ }

        outputs.present.clear()
        outputs.changed()

        assertEquals(1, released)
        assertTrue(outputs.observers.isEmpty())
        assertEquals(1, lost)
    }

    @Test
    fun `a stop does not wait for a write in progress`() {
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        outputs.present.add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        monitor.start(Monitoring(), STEREO)
        var stoppedDuringWrite = false
        whileWriting = {
            entered.countDown()
            // Hang guard only: a stop that waits for this write never counts the latch down.
            stoppedDuringWrite = stopped.await(60, TimeUnit.SECONDS)
        }
        val delivery = Thread { monitor.write(floatArrayOf(0f, 0f), 0, 1) }.also { it.start() }
        check(entered.await(60, TimeUnit.SECONDS)) { "the write never started" }

        monitor.stop()
        stopped.countDown()
        delivery.join()

        assertTrue(stoppedDuringWrite)
        assertEquals(1, released)
    }

    @Test
    fun `a track the platform cannot build is answered`() {
        outputs.present.add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        refuses = true

        val answer = monitor.start(Monitoring(), STEREO)

        assertEquals(UnsupportedCode.COMBINATION_NOT_OFFERED, assertIs<Support.No>(answer).reason.code)
    }
}
