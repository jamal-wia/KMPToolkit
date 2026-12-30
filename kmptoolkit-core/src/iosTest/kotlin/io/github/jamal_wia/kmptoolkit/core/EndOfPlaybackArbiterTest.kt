package io.github.jamal_wia.kmptoolkit.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The decision table of [EndOfPlaybackArbiter] over a scripted engine; a seek is identified by an object. */
@OptIn(ToolkitInternalApi::class)
class EndOfPlaybackArbiterTest {

    private class Seek(val targetMs: Long)

    private class Port : EndOfPlaybackPort<Seek> {
        override var durationMs: Long = 2_000L
        override var clockMs: Long = 0L
        var pending: Seek? = null
        override val pendingTargetMs: Long? get() = pending?.targetMs
        override var wantsToPlay: Boolean = true
        override var isLooping: Boolean = false
        val events: MutableList<String> = mutableListOf()
        val queued: MutableList<() -> Unit> = mutableListOf()

        override fun isPending(seek: Seek): Boolean = pending === seek
        override fun targetMsOf(seek: Seek): Long = seek.targetMs
        override fun seekToStart(): Seek = Seek(0L).also {
            pending = it
            events += "restart"
        }

        override fun resumeIfPlaying() {
            if (wantsToPlay) events += "resume"
        }

        override fun runBehindQueued(block: () -> Unit) {
            queued += block
        }

        override fun refresh() = Unit
        override fun reportCompletion() {
            events += "completed"
        }
    }

    private val port = Port()
    private val arbiter: EndOfPlaybackArbiter<Seek> = EndOfPlaybackArbiter(port)

    /** A seek the engine accepts; [completes] when the player finishes it at once. */
    private fun seek(targetMs: Long, completes: Boolean = true) {
        val seek = Seek(targetMs)
        port.pending = seek
        arbiter.seek(seek) {
            if (completes) {
                port.pending = null
                port.clockMs = targetMs
            }
        }
    }

    private fun reachEnd() {
        port.clockMs = port.durationMs
    }

    @Test
    fun anEndWithNoSeekCompletes() {
        reachEnd()
        arbiter.playedToEnd()
        assertEquals(listOf("completed"), port.events)
    }

    @Test
    fun anEndLeftByACompletedSeekIsDroppedAndTheSourceGoesOn() {
        reachEnd()
        seek(500L)
        arbiter.playedToEnd()
        assertEquals(listOf("resume", "resume"), port.events)
    }

    @Test
    fun anEndLeftByTwoCompletedSeeksIsStillDropped() {
        reachEnd()
        seek(500L)
        seek(800L)
        arbiter.playedToEnd()
        assertFalse("completed" in port.events, "${port.events}")
    }

    @Test
    fun aDroppedEndDoesNotDropTheNextOne() {
        reachEnd()
        seek(500L)
        arbiter.playedToEnd()
        reachEnd()
        arbiter.playedToEnd()
        assertEquals(1, port.events.count { it == "completed" })
    }

    @Test
    fun aPlayheadBackAtTheEndCompletes() {
        reachEnd()
        seek(500L)
        reachEnd()
        arbiter.playedToEnd()
        assertTrue("completed" in port.events, "${port.events}")
    }

    @Test
    fun aPendingSeekAwayDropsTheEnd() {
        seek(500L, completes = false)
        arbiter.playedToEnd()
        assertEquals(listOf("resume"), port.events)
    }

    @Test
    fun aPendingSeekOntoTheEndDoesNotDropIt() {
        seek(2_000L, completes = false)
        arbiter.playedToEnd()
        assertEquals(listOf("completed"), port.events)
    }

    @Test
    fun aCompletedSourceSoughtBackIsNotResumed() {
        reachEnd()
        arbiter.playedToEnd()
        seek(500L)
        assertEquals(listOf("completed"), port.events)
    }

    @Test
    fun aLoopingEndRestarts() {
        port.isLooping = true
        reachEnd()
        arbiter.playedToEnd()
        assertEquals(listOf("restart", "resume"), port.events)
    }

    @Test
    fun theLateEndOfASeekLeavesAPausedLoopingSourceWhereItIsUntilStart() {
        port.isLooping = true
        port.wantsToPlay = false
        seek(2_000L)
        arbiter.playedToEnd()
        assertEquals(emptyList(), port.events)
        port.wantsToPlay = true
        assertTrue(arbiter.start())
        assertEquals(listOf("restart", "resume"), port.events)
    }

    @Test
    fun aLoopingRestartWaitsBehindASeekOntoTheEndAndYieldsToALaterSeekAway() {
        port.isLooping = true
        seek(2_000L, completes = false)
        arbiter.playedToEnd()
        assertEquals(emptyList(), port.events)
        seek(500L, completes = false)
        port.queued.single().invoke()
        assertFalse("restart" in port.events, "${port.events}")
    }

    @Test
    fun aPlainStartIsLeftToTheEngine() {
        assertFalse(arbiter.start())
        assertEquals(emptyList(), port.events)
    }
}
