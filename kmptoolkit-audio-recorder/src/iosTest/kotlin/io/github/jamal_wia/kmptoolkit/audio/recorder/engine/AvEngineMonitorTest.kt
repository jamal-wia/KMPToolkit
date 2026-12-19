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

private class Node(val gain: Float) : MonitorNode {
    var muted: Boolean = false
    var closed: Boolean = false
    override fun setMuted(muted: Boolean) { this.muted = muted }
    override fun close() { closed = true }
}

private class MonitorPlatform : IosMonitorPlatform {
    var headphones: Boolean = true
    val nodes: MutableList<Node> = mutableListOf()
    override fun headphonesConnected(): Boolean = headphones
    override fun createNode(engine: AudioEngineInstance, gain: Float): MonitorNode = Node(gain).also { nodes += it }
}

class AvEngineMonitorTest {

    private val control = Control()
    private val port = Port()
    private val platform = MonitorPlatform()
    private val center = NSNotificationCenter()
    private val format = PcmFormat(48_000, 1, SampleFormat.FLOAT32)

    private fun monitor(manages: Boolean = true) = AvEngineMonitor(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        managesAudioSession = manages,
        eventDispatcher = UnconfinedTestDispatcher(),
    )

    @Test
    fun withoutHeadphones_monitoringIsRefusedUnlessTheRequestAllowsTheSpeaker() = runTest {
        platform.headphones = false
        val monitor = monitor()

        assertIs<Support.No>(monitor.start(Monitoring(), format))
        assertEquals(0, platform.nodes.size)
        assertEquals(Support.Supported, monitor.start(Monitoring(requireHeadphones = false), format))
    }

    @Test
    fun start_wiresTheInputAndRunsTheEngine() = runTest {
        monitor().start(Monitoring(gain = 0.5f), format)

        assertEquals(0.5f, platform.nodes.single().gain)
        assertEquals(true, port.instances.single().isRunning)
    }

    @Test
    fun routeToTheSpeaker_mutes_andHeadphonesBackUnmute() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        platform.headphones = false
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        assertEquals(true, platform.nodes.single().muted)
        port.changed()
        assertEquals(true, platform.nodes.last().muted)
        platform.headphones = true
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)

        assertEquals(false, platform.nodes.last().muted)
    }

    @Test
    fun configurationChange_rewiresTheInput() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        port.instances.single().stop()
        port.changed()

        val (old, new) = platform.nodes
        assertEquals(true, old.closed)
        assertEquals(false, new.closed)
        assertEquals(true, port.instances.single().isRunning)
    }

    @Test
    fun stop_closesTheNodeAndReleasesTheSession() = runTest {
        val monitor = monitor()
        monitor.start(Monitoring(), format)
        monitor.stop()
        monitor.stop()

        assertEquals(true, platform.nodes.single().closed)
        // A monitor that ran alone stopped the music of other apps, which is told it may go on.
        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
    }

    @Test
    fun anAppOwnedSession_isNotTouched() = runTest {
        val monitor = monitor(manages = false)
        assertEquals(Support.Supported, monitor.start(Monitoring(), format))
        monitor.stop()

        assertEquals(emptyList(), control.log)
    }
}
