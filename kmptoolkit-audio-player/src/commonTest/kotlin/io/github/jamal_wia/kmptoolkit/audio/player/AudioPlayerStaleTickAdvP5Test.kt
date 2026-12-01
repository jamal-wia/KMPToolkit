package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 5 (contract lawyer, mutation survivors): "a no-op if polling was stopped or restarted since" (the poll tick's
 * own KDoc) and `PlaybackEngine.supportedSpeedRange`: "The player reads it once, when it is created".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerStaleTickAdvP5Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun staleTickTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    /** Runs [onSeek] inside the next `seekTo`, on the player's thread, with the player's lock held. */
    private class SeekHookEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var onSeek: (() -> Unit)? = null

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            val hook: (() -> Unit)? = onSeek
            onSeek = null
            hook?.invoke()
        }
    }

    /**
     * A tick of poller 1 is queued (virtual time advanced inside an engine call, so the lock is held) in the same transition
     * that replaces poller 1 by poller 2 (a repeat-One restart of a completion the platform posted just as the mode
     * changed). The queued tick belongs to a stopped poller and must do nothing: it reads no position and writes nothing,
     * and the live poller's own tick is the only one that does.
     */
    @Test
    fun `a tick queued by a poller that was replaced in the same transition reads nothing`() = staleTickTest {
        val inner = RecordingPlaybackEngine()
        val engine = SeekHookEngine(inner)
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        made += player
        player.prepare(source)
        player.play()
        player.setRepeatMode(RepeatMode.One)
        runCurrent()
        val readsBefore: Int = inner.positionReads
        engine.onSeek = {
            // Poller 1's delay fires now: its tick can only queue, the transition holds the lock.
            testScheduler.advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
            testScheduler.runCurrent()
        }

        inner.listener!!.onCompleted()

        assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value, "control: the completion restarted the source under One")
        assertEquals(readsBefore, inner.positionReads, "the stopped poller's queued tick read the position")
        // Control: the live poller does read, one interval later.
        testScheduler.advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
        testScheduler.runCurrent()
        assertEquals(readsBefore + 1, inner.positionReads, "control: the new poller ticked once")
    }

    private class CountingRangeEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var rangeReads: Int = 0

        override val supportedSpeedRange: ClosedFloatingPointRange<Float>
            get() {
                rangeReads++
                return 0.5f..2f
            }
    }

    @Test
    fun `the supported speed range is read once when the player is created`() = staleTickTest {
        val engine = CountingRangeEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        made += player
        assertEquals(1, engine.rangeReads, "control: the range was read when the player was created")
        player.prepare(source)
        player.setPlaybackSpeed(10f)
        player.play()
        player.setPlaybackSpeed(0.1f)
        player.pause()
        player.unload()
        player.prepare(source)
        player.play()
        assertEquals(0.5f..2f, player.playbackSpeedRange)
        assertEquals(0.5f, player.playbackSpeedFlow.value)
        assertEquals(1, engine.rangeReads, "the range was read again after creation")
    }
}
