@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import platform.AVFAudio.AVAudioEngine

/** A queue that runs on the caller and an engine that writes what is done to it into one log. */
private class FakePort : AudioEnginePort {
    val log: MutableList<String> = mutableListOf()
    var depth: Int = 0
    var opened: Int = 0
    var refuseStart: Boolean = false
    var refuseVoiceProcessing: Boolean = false
    lateinit var engine: FakeEngine
    private var configurationChange: () -> Unit = {}

    override fun <T> onQueue(block: () -> T): T {
        depth++
        try {
            return block()
        } finally {
            depth--
        }
    }

    override fun open(onConfigurationChange: () -> Unit): AudioEngineInstance {
        add("open")
        opened++
        configurationChange = onConfigurationChange
        engine = FakeEngine()
        return engine
    }

    /** The system stops the engine and posts the notification, which arrives on the queue. */
    fun changeConfiguration() {
        val notify: () -> Unit = configurationChange
        engine.isRunning = false
        onQueue { notify() }
    }

    fun add(entry: String) {
        assertTrue(depth > 0, "'$entry' happened off the engine queue")
        log.add(entry)
    }

    inner class FakeEngine : AudioEngineInstance {
        override val engine: AVAudioEngine? = null
        override var isRunning: Boolean = false

        override fun setVoiceProcessing(enabled: Boolean) {
            assertTrue(!isRunning, "voice processing changed while the engine runs")
            if (refuseVoiceProcessing) throw AudioEngineException("no voice processing")
            add("voiceProcessing $enabled")
        }

        override fun start() {
            if (refuseStart) throw AudioEngineException("no start")
            add("start")
            isRunning = true
        }

        override fun stop() {
            add("stop")
            isRunning = false
        }

        override fun close() {
            add("close")
        }
    }
}

private class FakeClient(
    private val port: FakePort,
    private val name: String,
    override val kind: AudioEngineClientKind,
    override val voiceProcessing: Boolean = false,
) : AudioEngineClient {
    var failAttach: Boolean = false
    var failures: MutableList<Throwable> = mutableListOf()
    var onChange: () -> Unit = {}

    override fun onAttach(engine: AudioEngineInstance) {
        if (failAttach) error("cannot attach $name")
        port.add("attach $name")
    }

    override fun onDetach(engine: AudioEngineInstance) {
        port.add("detach $name")
    }

    override fun onConfigurationChange(engine: AudioEngineInstance) {
        port.add("change $name")
        onChange()
    }

    override fun onEngineFailed(error: Throwable) {
        failures.add(error)
    }
}

class SharedAudioEngineTest {

    private val port = FakePort()
    private val host = newAudioEngineHost(port)

    private fun player(name: String = "player") = FakeClient(port, name, AudioEngineClientKind.PLAYER)

    private fun capture(voiceProcessing: Boolean = false) =
        FakeClient(port, "capture", AudioEngineClientKind.INPUT, voiceProcessing)

    @Test
    fun `the engine is opened by the first lease and dropped by the last`() {
        val first = host.attach(player("a"))
        val second = host.attach(player("b"))
        first.start()
        second.start()

        first.release()
        assertEquals(true, port.engine.isRunning)
        second.release()

        assertEquals(1, port.opened)
        assertEquals(
            listOf("open", "attach a", "attach b", "start", "detach a", "detach b", "stop", "close"),
            port.log,
        )
    }

    @Test
    fun `a new lease after the last release opens a new engine`() {
        host.attach(player()).release()
        host.attach(player())

        assertEquals(2, port.opened)
    }

    @Test
    fun `the engine runs while some lease needs it`() {
        val first = host.attach(player("a"))
        val second = host.attach(player("b"))
        first.start()
        second.start()

        first.stop()
        assertEquals(true, port.engine.isRunning)
        second.stop()
        assertEquals(false, port.engine.isRunning)
        second.start()
        assertEquals(true, port.engine.isRunning)
    }

    @Test
    fun `releasing the only lease that needs the engine stops it and keeps it`() {
        val running = host.attach(player("a"))
        host.attach(player("b"))
        running.start()

        running.release()

        assertEquals(false, port.engine.isRunning)
        assertEquals(0, port.log.count { it == "close" })
    }

    @Test
    fun `a refused start is thrown and the lease does not need the engine`() {
        val lease = host.attach(player())
        port.refuseStart = true

        assertFailsWith<AudioEngineException> { lease.start() }
        port.refuseStart = false
        port.changeConfiguration()

        assertEquals(0, port.log.count { it == "start" })
    }

    @Test
    fun `releasing twice detaches once and a released lease cannot start`() {
        val lease = host.attach(player())
        host.attach(player("b"))

        lease.release()
        lease.release()
        lease.stop()

        assertEquals(1, port.log.count { it == "detach player" })
        assertFailsWith<AudioEngineException> { lease.start() }
    }

    @Test
    fun `only the input client sets voice processing`() {
        val playback = host.attach(FakeClient(port, "player", AudioEngineClientKind.PLAYER, voiceProcessing = true))
        val monitor = host.attach(FakeClient(port, "monitor", AudioEngineClientKind.MONITOR, voiceProcessing = true))

        playback.release()
        monitor.release()

        assertEquals(0, port.log.count { it.startsWith("voiceProcessing") })
    }

    @Test
    fun `voice processing is switched with the engine stopped and switched off when the input leaves`() {
        host.attach(player()).start()
        port.log.clear()

        val input = host.attach(capture(voiceProcessing = true))
        input.release()

        assertEquals(
            listOf(
                "stop", "voiceProcessing true", "attach capture", "start",
                "detach capture", "stop", "voiceProcessing false", "start",
            ),
            port.log,
        )
    }

    @Test
    fun `a second input client is refused`() {
        host.attach(capture())

        assertFailsWith<AudioEngineException> { host.attach(capture()) }

        assertEquals(1, port.log.count { it == "attach capture" })
    }

    @Test
    fun `a failed attach leaves no engine behind`() {
        val client = capture(voiceProcessing = true)
        client.failAttach = true

        assertFailsWith<IllegalStateException> { host.attach(client) }

        assertEquals(listOf("open", "voiceProcessing true", "voiceProcessing false", "close"), port.log)
    }

    @Test
    fun `a refused voice processing leaves the other clients running`() {
        host.attach(player()).start()
        port.refuseVoiceProcessing = true

        assertFailsWith<AudioEngineException> { host.attach(capture(voiceProcessing = true)) }

        assertEquals(true, port.engine.isRunning)
        assertEquals(0, port.log.count { it == "close" })
    }

    @Test
    fun `a configuration change reaches every client once and then restarts the engine`() {
        host.attach(player("a")).start()
        host.attach(player("b"))
        port.log.clear()

        port.changeConfiguration()

        assertEquals(listOf("change a", "change b", "start"), port.log)
    }

    @Test
    fun `a configuration change does not start an engine nobody needs`() {
        host.attach(player())

        port.changeConfiguration()

        assertEquals(0, port.log.count { it == "start" })
    }

    @Test
    fun `a failed restart is reported to the clients that need the engine`() {
        val running = player("a")
        val idle = player("b")
        host.attach(running).start()
        host.attach(idle)
        port.refuseStart = true

        port.changeConfiguration()

        assertEquals(1, running.failures.size)
        assertEquals(0, idle.failures.size)
    }

    @Test
    fun `a client that throws on a change is told and the others still hear of it`() {
        val broken = player("a")
        broken.onChange = { error("cannot rebuild") }
        host.attach(broken)
        host.attach(player("b"))

        port.changeConfiguration()

        assertEquals("cannot rebuild", broken.failures.single().message)
        assertEquals(1, port.log.count { it == "change b" })
    }

    @Test
    fun `a change of a dropped engine is ignored`() {
        val lease = host.attach(player())
        val first = port.log
        lease.release()
        first.clear()

        port.changeConfiguration()

        assertEquals(emptyList<String>(), port.log)
    }

    @Test
    fun `a client that releases during a change is not told again and the last release drops the engine`() {
        val first = player("a")
        lateinit var secondLease: AudioEngineLease
        lateinit var firstLease: AudioEngineLease
        first.onChange = {
            secondLease.release()
            firstLease.release()
        }
        firstLease = host.attach(first)
        secondLease = host.attach(player("b"))
        port.log.clear()

        port.changeConfiguration()

        assertEquals(listOf("change a", "detach b", "detach a", "close"), port.log)
    }

    // --- the real serial queue ---

    @Test
    fun `the platform queue can be entered again from itself and carries exceptions out`() {
        assertEquals(3, PlatformAudioEnginePort.onQueue { PlatformAudioEnginePort.onQueue { 3 } })
        val failure = assertFailsWith<AudioEngineException> {
            PlatformAudioEnginePort.onQueue<Unit> { throw AudioEngineException("thrown on the queue") }
        }
        assertEquals("thrown on the queue", failure.message)
    }
}
