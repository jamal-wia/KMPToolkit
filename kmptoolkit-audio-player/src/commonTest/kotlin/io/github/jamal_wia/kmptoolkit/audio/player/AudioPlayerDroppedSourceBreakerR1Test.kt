package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 1 of group grp-b (ticket 7.0.0): G2 across a `prepare` that replaces a loaded source.
 *
 * Contract (PLAN 8.1 "A late report of a dropped source can no longer complete or fail the next one (G2)", 6.6 "Late
 * reports across unload/prepare", `AudioPlayer.prepare` KDoc "Any previously loaded source is discarded first",
 * `AudioPlayer.isBufferingFlow` "reset to false on ... every new prepare"): once `prepare(B)` has begun, nothing the
 * previous source A reports may become B's outcome.
 *
 * The engine here obeys the [PlaybackEngine] contract: it may report for A for as long as A is loaded (no `release()`
 * has dropped it and no `load()` has replaced it yet), and never after. The report is fired by a collector on
 * [Dispatchers.Unconfined] the moment the player publishes [PlayerState.Preparing] for B, which is a moment a platform
 * thread can hit: A's stream is still loaded in the engine then, because the player has not told the engine to drop
 * it. Mutation by reading: a player that frees the engine's source at the start of `prepare` (the video player's
 * "Dropped sources" rule, `EngineVideoPlayer.kt` prepare start, `engineHoldsSource`) turns these green; today's
 * `EngineAudioPlayer.prepare`, which only bumps the epoch and leaves A loaded until the engine's own `load` replaces
 * it, attributes A's report to B.
 */
class AudioPlayerDroppedSourceBreakerR1Test {

    /** Knows whether the previous source is still loaded, and reports for it only while it is. */
    private class DropTrackingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        /** A source is loaded and has not been dropped by release() or replaced by a later load(). */
        var holdsSource: Boolean = false
            private set

        /** Times a report of the previous source was actually made (control: the race was hit). */
        var reportsOfPrevious: Int = 0
            private set

        override suspend fun load(source: AudioSource) {
            // load() discards anything loaded before (PlaybackEngine.load KDoc).
            holdsSource = false
            inner.load(source)
            holdsSource = true
        }

        override fun release() {
            holdsSource = false
            inner.release()
        }

        /** What the platform thread of the previous source does, if that source is still loaded. */
        fun reportForPreviousIfLoaded(report: (PlaybackEngineListener) -> Unit) {
            if (!holdsSource) return
            val listener: PlaybackEngineListener = inner.listener ?: return
            reportsOfPrevious++
            report(listener)
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer = createAudioPlayer(
        engine,
        AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        StandardTestDispatcher(testScheduler),
    )

    /**
     * Loads A, then arms [report] to fire (if A is still loaded) as B's `Preparing` is published, and prepares B.
     * Returns the player with B's prepare finished.
     */
    private suspend fun TestScope.replaceWhileReporting(
        engine: DropTrackingEngine,
        report: (PlaybackEngineListener) -> Unit,
    ): AudioPlayer {
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.play()
        var armed = true
        backgroundScope.launch(Dispatchers.Unconfined) {
            player.stateFlow.collect { state: PlayerState ->
                if (armed && state is PlayerState.Preparing) {
                    armed = false
                    engine.reportForPreviousIfLoaded(report)
                }
            }
        }
        player.prepare(AudioSource.Remote("https://example.test/b.mp3"))
        assertFalse(armed, "control: the collector saw B's Preparing")
        return player
    }

    @Test
    fun `a failure of the replaced source does not fail the source that replaced it`() = runTest {
        val engine = DropTrackingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = replaceWhileReporting(engine) { it.onFailed(IllegalStateException("A's stream died")) }
        try {
            assertEquals(
                PlayerState.Ready(10_000L),
                player.stateFlow.value,
                "B loaded fine but ended as ${player.stateFlow.value}; reports of A made after B began: ${engine.reportsOfPrevious}",
            )
        } finally {
            player.release()
        }
    }

    @Test
    fun `a stall of the replaced source does not reach the Ready of the source that replaced it`() = runTest {
        val engine = DropTrackingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = replaceWhileReporting(engine) { it.onBufferingChanged(true) }
        try {
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertFalse(
                player.isBufferingFlow.value,
                "B never stalled but is reported buffering; reports of A made after B began: ${engine.reportsOfPrevious}",
            )
        } finally {
            player.release()
        }
    }

    @Test
    fun `control - a completion of the replaced source does not complete the source that replaced it`() = runTest {
        val engine = DropTrackingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = replaceWhileReporting(engine) { it.onCompleted() }
        try {
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `control - a stall the new source reports while it loads is still published with Ready`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = DropTrackingEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
            // B's own stall, reported from inside its load once A is gone: a report of the loading source.
            inner.afterLoad = { inner.listener?.onBufferingChanged(true) }
            player.prepare(AudioSource.Remote("https://example.test/b.mp3"))
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertTrue(player.isBufferingFlow.value, "a stall of the loading source is held and published at Ready")
        } finally {
            player.release()
        }
    }
}
