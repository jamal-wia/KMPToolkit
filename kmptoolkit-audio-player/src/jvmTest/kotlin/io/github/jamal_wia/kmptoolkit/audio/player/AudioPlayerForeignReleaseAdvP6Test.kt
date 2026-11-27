package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (hostile engine, foreign threads): an engine whose `release()` hands reports to another thread and WAITS
 * for that thread, as a native engine does when it joins its callback thread.
 *
 * Sentences: `PlaybackEngineListener` "Its methods must return without waiting for another thread: an engine may call them
 * while holding a lock of its own, and its `release()` waits for a call already running"; `AudioPlayer` lifecycle rule 6
 * "Late callbacks from the platform ... are dropped instead of resurrecting a dead player's state"; `PlaybackEngine` "A call
 * already running on another thread has returned before release returns".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerForeignReleaseAdvP6Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")
    private val next: AudioSource = AudioSource.Remote("https://example.test/next.mp3")

    private class JoiningReleaseEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var reportsFromRelease: Boolean = false
        var joinedInTime: Int = 0
        var spawned: Int = 0

        /** The sink the player installed, kept after the player detaches it: a native callback thread holds its own reference. */
        private var captured: PlaybackEngineListener? = null

        override fun setListener(listener: PlaybackEngineListener?) {
            if (listener != null) captured = listener
            inner.setListener(listener)
        }

        override fun release() {
            if (reportsFromRelease) {
                spawned++
                val listener: PlaybackEngineListener = captured!!
                val reporter: Thread = thread(name = "p6-release-reporter") {
                    listener.onBufferingChanged(true)
                    listener.onFailed(IllegalStateException("late failure of the dropped source"))
                    listener.onCompleted()
                }
                reporter.join(10_000L)
                if (!reporter.isAlive) joinedInTime++
            }
            inner.release()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `reports a release waits for are dropped when it is an unload`() = runTest(timeout = 60.seconds) {
        val inner = RecordingPlaybackEngine()
        val engine = JoiningReleaseEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(source)
            player.play()
            engine.reportsFromRelease = true

            player.unload()
            runCurrent()

            assertEquals(1, engine.spawned, "control: the engine reported from a thread inside release")
            assertEquals(1, engine.joinedInTime, "the engine's join returned: the player's callbacks never waited for the lock")
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertFalse(player.isBufferingFlow.value)
            engine.reportsFromRelease = false
            player.prepare(next)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the dropped source's reports did not reach the next one")
            assertFalse(player.isBufferingFlow.value)
        } finally {
            engine.reportsFromRelease = false
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `reports a release waits for are dropped when it frees the source of a replacing prepare`() = runTest(timeout = 60.seconds) {
        val inner = RecordingPlaybackEngine()
        val engine = JoiningReleaseEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(source)
            player.play()
            engine.reportsFromRelease = true

            player.prepare(next)
            engine.reportsFromRelease = false

            assertEquals(1, engine.spawned, "control: the engine reported from a thread inside release")
            assertEquals(1, engine.joinedInTime)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "a late failure or end of the replaced source won")
            assertFalse(player.isBufferingFlow.value)
            // Control: a report of the live source from another thread does take effect.
            val reporter: Thread = thread { inner.listener!!.onFailed(IllegalStateException("live failure")) }
            reporter.join(10_000L)
            assertFalse(reporter.isAlive)
            assertIs<PlayerState.Error>(player.stateFlow.value, "control: a live report is applied")
        } finally {
            engine.reportsFromRelease = false
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `reports a release waits for leave a released player idle`() = runTest(timeout = 60.seconds) {
        val inner = RecordingPlaybackEngine()
        val engine = JoiningReleaseEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(source)
            player.play()
            engine.reportsFromRelease = true

            player.release()
            runCurrent()

            assertEquals(1, engine.spawned, "control: the engine reported from a thread inside release")
            assertEquals(1, engine.joinedInTime)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value)
            assertFalse(player.isBufferingFlow.value)
            assertEquals(1, inner.disposeCount, "dispose ran once, after the release")
            assertTrue(inner.freeLog.last() == "dispose", "dispose is the last call: ${inner.freeLog}")
        } finally {
            engine.reportsFromRelease = false
        }
    }
}
