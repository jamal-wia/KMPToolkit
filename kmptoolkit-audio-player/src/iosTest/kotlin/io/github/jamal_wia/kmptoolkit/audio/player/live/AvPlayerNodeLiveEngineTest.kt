@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import kotlinx.coroutines.Job
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEnginePort
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCategory
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionControl
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.core.audio.SessionSnapshot
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.Foundation.NSNotificationCenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class Control : AudioSessionControl {
    val log: MutableList<String> = mutableListOf()
    val options: MutableList<AudioSessionOptions> = mutableListOf()
    override fun snapshot(): SessionSnapshot = SessionSnapshot(null, null, 0u)
    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        log += "configure $category"
        this.options += options
    }
    override fun activate() { log += "activate" }
    override fun deactivate() { log += "deactivate" }
    override fun restore(snapshot: SessionSnapshot) { log += "restore" }
    override fun setPreferredInput(port: String?) = Unit
}

private class Instance : AudioEngineInstance {
    override val engine: AVAudioEngine? = null
    override var isRunning: Boolean = false
    override fun setVoiceProcessing(enabled: Boolean) = Unit
    override fun start() { isRunning = true }
    override fun stop() { isRunning = false }
    override fun close() = Unit
}

private class Port : AudioEnginePort {
    lateinit var instance: Instance
    var changed: () -> Unit = {}
    var reset: () -> Unit = {}
    override fun <T> onQueue(block: () -> T): T = block()
    override fun open(onConfigurationChange: () -> Unit): AudioEngineInstance {
        changed = onConfigurationChange
        return Instance().also { instance = it }
    }
    override fun observeMediaServicesReset(onReset: () -> Unit) { reset = onReset }
}

private class Node : LiveNode {
    val pending: MutableList<() -> Unit> = mutableListOf()
    var playing: Boolean = false
    var closed: Boolean = false
    var scheduled: Int = 0
    var frames: Int = 0
    var refuseSchedule: Boolean = false
    override fun schedule(samples: FloatArray, frames: Int, onPlayed: () -> Unit) {
        if (refuseSchedule) throw AudioEngineException("refused")
        scheduled++
        this.frames = frames
        pending += onPlayed
    }
    var refusePlay: Boolean = false
    override fun play() {
        if (refusePlay) throw AudioEngineException("refused")
        playing = true
    }
    override fun pause() { playing = false }
    override fun stop() {
        playing = false
        val dropped = pending.toList()
        pending.clear()
        dropped.forEach { it() }
    }
    override fun close() { closed = true }
    fun playOne() = pending.removeAt(0).invoke()
}

private class Platform : IosLivePlatform {
    val nodes: MutableList<Node> = mutableListOf()
    override fun createNode(engine: AudioEngineInstance, format: LiveAudioFormat, volume: Float): LiveNode =
        Node().also { nodes += it }
    override fun hasEarpiece(): Boolean = true
    override fun outputRoute(): AudioOutputKind = AudioOutputKind.LOUDSPEAKER
    var delay: Double = 0.0
    override fun outputDelaySeconds(): Double = delay
}

private class Source : LiveRenderSource {
    var rendered: Int = 0
    val events: MutableList<String> = mutableListOf()
    override fun render(destination: FloatArray, offset: Int, frames: Int): Int {
        rendered++
        return frames
    }
    override fun onRouteChanged(output: AudioOutputKind) { events += "route $output" }
    override fun onInterrupted() { events += "interrupted" }
    override fun onInterruptionEnded(shouldResume: Boolean) { events += "ended $shouldResume" }
    override fun onFailed(error: LivePlaybackError) { events += "failed" }
}

class AvPlayerNodeLiveEngineTest {

    private val control = Control()
    private val port = Port()
    private val platform = Platform()
    private val source = Source()
    private val center = NSNotificationCenter()

    private val engine = AvPlayerNodeLiveEngine(
        session = newAudioSessionCoordinator(control, center),
        host = newAudioEngineHost(port),
        platform = platform,
        managesAudioSession = true,
        eventDispatcher = UnconfinedTestDispatcher(),
    )

    private val node: Node get() = platform.nodes.last()

    @Test
    fun anAppOwnedSession_isNotTouched() {
        val unmanaged = AvPlayerNodeLiveEngine(
            session = newAudioSessionCoordinator(control, center),
            host = newAudioEngineHost(port),
            platform = platform,
            managesAudioSession = false,
            eventDispatcher = UnconfinedTestDispatcher(),
        )
        assertIs<LiveResult.Success<Unit>>(unmanaged.open(LiveAudioFormat(16_000, 1), LivePlaybackUsage.MEDIA, 1f))
        unmanaged.close()

        assertEquals(emptyList<String>(), control.log.toList())
    }

    @Test
    fun eachAudioFocus_asksTheSessionForItsOptions_andGivesOtherAudioBackOnlyWhereItShould() {
        class Asked(val options: AudioSessionOptions, val deactivated: Boolean)

        fun asked(focus: OtherAppsAudio?, usage: LivePlaybackUsage): Asked {
            val control = Control()
            val engine = AvPlayerNodeLiveEngine(
                session = newAudioSessionCoordinator(control, NSNotificationCenter()),
                host = newAudioEngineHost(Port()),
                platform = Platform(),
                managesAudioSession = true,
                eventDispatcher = UnconfinedTestDispatcher(),
            )
            assertIs<LiveResult.Success<Unit>>(engine.setOtherApps(focus))
            assertIs<LiveResult.Success<Unit>>(engine.open(LiveAudioFormat(16_000, 1), usage, 1f))
            val options: AudioSessionOptions = control.options.single()
            engine.close()
            return Asked(options, "deactivate" in control.log)
        }

        val expected: List<Triple<OtherAppsAudio?, AudioSessionOptions, Boolean>> = listOf(
            Triple(null, AudioSessionOptions(), true),
            Triple(OtherAppsAudio.STOP, AudioSessionOptions(), false),
            Triple(OtherAppsAudio.PAUSE, AudioSessionOptions(), true),
            Triple(OtherAppsAudio.DUCK, AudioSessionOptions(duckOthers = true), true),
            Triple(OtherAppsAudio.MIX, AudioSessionOptions(mixWithOthers = true), false),
        )
        assertEquals((listOf(null) + OtherAppsAudio.entries).toSet(), expected.map { it.first }.toSet())
        for ((focus, options, deactivated) in expected) {
            val result: Asked = asked(focus, LivePlaybackUsage.MEDIA)
            assertEquals(options, result.options, "$focus")
            assertEquals(deactivated, result.deactivated, "$focus")
        }
        // A conversation only pauses what it interrupts.
        assertTrue(asked(null, LivePlaybackUsage.VOICE_COMMUNICATION).deactivated)
    }

    @Test
    fun anAppOwnedSession_takesOnlyByUsage() {
        val unmanaged = AvPlayerNodeLiveEngine(
            session = newAudioSessionCoordinator(control, center),
            host = newAudioEngineHost(port),
            platform = platform,
            managesAudioSession = false,
            eventDispatcher = UnconfinedTestDispatcher(),
        )

        for (focus in (listOf(null) + OtherAppsAudio.entries)) {
            val result: LiveResult<Unit> = unmanaged.setOtherApps(focus)
            if (focus == null) {
                assertIs<LiveResult.Success<Unit>>(result)
            } else {
                val error = assertIs<LivePlaybackError.UnsupportedOtherApps>(result.errorOrNull())
                assertEquals(UnsupportedCode.COMBINATION_NOT_OFFERED, error.reason.code)
            }
        }
        assertEquals(emptyList<String>(), control.log.toList())
    }

    private fun started() {
        assertIs<LiveResult.Success<Unit>>(engine.open(LiveAudioFormat(16_000, 1), LivePlaybackUsage.MEDIA, 1f))
        engine.setRenderSource(source)
        assertIs<LiveResult.Success<Unit>>(engine.start())
    }

    @Test
    fun start_keepsThreeBuffersQueued_onAPlaybackOnlySession() {
        started()

        assertEquals("configure PLAYBACK", control.log.first())
        assertEquals(3, node.scheduled)
        assertEquals(320, node.frames)
        node.playOne()
        assertEquals(4, node.scheduled)
        assertEquals(3, node.pending.size)
    }

    @Test
    fun pause_stopsPullingUntilStartedAgain() {
        started()
        engine.pause()
        node.playOne()

        assertEquals(3, source.rendered)
        engine.start()
        assertEquals(4, source.rendered)
    }

    @Test
    fun flush_dropsWhatWasPulled_andQueuesAnew() {
        started()
        engine.flush()

        assertEquals(6, node.scheduled)
        assertEquals(3, node.pending.size)
        assertTrue(node.playing)
    }

    @Test
    fun aStoppedEngine_neverHasItsNodePlayed() {
        started()
        // The system stops the engine (a call, unplugged headphones) before anyone is told.
        port.instance.stop()

        engine.flush()

        assertFalse(node.playing)
        assertEquals(3, node.scheduled)
        port.changed()
        assertTrue(node.playing)
    }

    @Test
    fun aPlayTheSystemRefuses_doesNotEscapeFlush() {
        started()
        node.refusePlay = true

        engine.flush()

        assertFalse(node.playing)
        assertEquals(3, node.scheduled)
    }

    @Test
    fun aBufferTheSystemRefusesToSchedule_isNotWaitedForByDrain() = runTest {
        started()
        node.refuseSchedule = true
        repeat(3) { node.playOne() }

        val drained: Job = launch(UnconfinedTestDispatcher(testScheduler)) { engine.drain() }

        assertTrue(drained.isCompleted)
        drained.cancel()
    }

    @Test
    fun moreThanTwoChannels_haveADiscreteLayout() {
        for (channels in 1..8) {
            val format = livePlaybackFormat(48_000, channels)
            assertEquals(channels.toUInt(), format.channelCount)
        }
    }

    @Test
    fun theQueueCoversTheDelayOfTheOutput() {
        platform.delay = 0.2
        started()
        // Three buffers of 20 ms ahead, plus the 200 ms between rendering a buffer and hearing it.
        assertEquals(13, node.scheduled)

        platform.delay = 0.0
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null, null)
        repeat(11) { node.playOne() }
        assertEquals(3, node.pending.size)
    }

    @Test
    fun drain_returnsOnceWhatWasPulledBeforeItWasPlayed() = runTest(UnconfinedTestDispatcher()) {
        started()
        var drained = false
        val job = launch {
            engine.drain()
            drained = true
        }
        node.playOne()
        node.playOne()
        assertFalse(drained)
        node.playOne()

        assertTrue(drained)
        job.cancel()
    }

    @Test
    fun configurationChange_movesPlaybackToANewNode() {
        started()
        port.instance.stop()
        port.changed()

        assertEquals(2, platform.nodes.size)
        assertTrue(platform.nodes.first().closed)
        assertTrue(node.playing)
        assertEquals(3, node.pending.size)
    }

    @Test
    fun interruption_isReported_andStartRestartsTheStoppedEngine() {
        started()
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan),
        )
        port.instance.stop()
        assertFalse(node.playing)
        node.playOne()
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeEnded),
        )
        assertFalse(node.playing)
        assertEquals(3, source.rendered)
        engine.start()

        assertEquals(listOf("interrupted", "ended false"), source.events)
        assertTrue(node.playing)
        assertTrue(port.instance.isRunning)
    }

    @Test
    fun mediaServicesReset_failsTheOutput() {
        started()
        port.reset()

        assertEquals(listOf("failed"), source.events)
    }

    @Test
    fun close_releasesTheSession_andNothingIsPulledAfterwards() {
        started()
        val last = node
        engine.close()
        engine.close()
        last.playOne()

        assertEquals(3, source.rendered)
        assertTrue(last.closed)
        assertEquals(listOf("restore", "deactivate"), control.log.toList().takeLast(2))
    }
}
