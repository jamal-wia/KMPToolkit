@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private class Node : MonitorNode {
    var playing: Boolean = false
    var closed: Boolean = false
    val played: MutableList<() -> Unit> = mutableListOf()
    override fun schedule(samples: FloatArray, offset: Int, frames: Int, onPlayed: () -> Unit) { played += onPlayed }
    override fun play() { playing = true }
    override fun close() { closed = true }
}

private class MonitorPlatform : IosMonitorPlatform {
    var headphones: Boolean = true
    val nodes: MutableList<Node> = mutableListOf()
    override fun headphonesConnected(): Boolean = headphones
    override fun createNode(engine: AudioEngineInstance, format: PcmFormat, gain: Float): MonitorNode =
        Node().also { nodes += it }
}

class AvEngineMonitorTest {

    private val control = Control()
    private val port = Port()
    private val platform = MonitorPlatform()
    private val center = NSNotificationCenter()
    private val format = PcmFormat(48_000, 1, SampleFormat.FLOAT32)

    private fun monitor() = AvEngineMonitor(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        eventDispatcher = UnconfinedTestDispatcher(),
    )

    private fun AvEngineMonitor.write() = write(FloatArray(480), 0, 480)

    @Test
    fun withoutHeadphones_monitoringIsRefusedUnlessTheRequestAllowsTheSpeaker() = runTest {
        platform.headphones = false
        val monitor = monitor()

        assertIs<Support.No>(monitor.start(Monitoring(), format))
        assertEquals(0, platform.nodes.size)
        assertEquals(Support.Supported, monitor.start(Monitoring(requireHeadphones = false), format))
    }

    @Test
    fun write_dropsBlocksOnceTheQueueIsFull_andResumesWhenOnePlayed() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        val node = platform.nodes.single()
        repeat(6) { monitor.write() }
        assertEquals(4, node.played.size)
        node.played.first().invoke()
        monitor.write()

        assertEquals(5, node.played.size)
        assertEquals(true, node.playing)
    }

    @Test
    fun routeToTheSpeaker_mutes_andHeadphonesBackUnmute() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        platform.headphones = false
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        monitor.write()
        assertEquals(0, platform.nodes.single().played.size)
        platform.headphones = true
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        monitor.write()

        assertEquals(1, platform.nodes.single().played.size)
    }

    @Test
    fun configurationChange_replacesTheNodeAndPlaysItOnARunningEngine() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        port.instances.single().stop()
        port.changed()
        monitor.write()

        val (old, new) = platform.nodes
        assertEquals(true, old.closed)
        assertEquals(true, new.playing)
        assertEquals(1, new.played.size)
        assertEquals(true, port.instances.single().isRunning)
    }

    @Test
    fun stop_closesTheNodeAndReleasesTheSession() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        monitor.stop()
        monitor.stop()
        monitor.write()

        assertEquals(true, platform.nodes.single().closed)
        assertEquals("restore", control.log.last())
    }
}
