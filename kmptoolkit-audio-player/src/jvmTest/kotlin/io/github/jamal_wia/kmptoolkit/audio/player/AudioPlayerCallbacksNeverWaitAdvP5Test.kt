package io.github.jamal_wia.kmptoolkit.audio.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * `EngineAudioPlayer` KDoc, "One transition at a time": "Transport calls wait for the lock; engine callbacks and poll
 * ticks never wait — they are handed to the thread holding it." `PlaybackEngineListener`: "Its methods must return without
 * waiting for another thread: an engine may call them while holding a lock of its own, and its `release()` waits for a
 * call already running." A listener call made on a platform thread while another thread is blocked inside an engine call
 * (so it holds the player's lock) must return at once, and what it reported must still be applied afterwards.
 */
class AudioPlayerCallbacksNeverWaitAdvP5Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** `pause()` parks on [entered]/[proceed] so the test can hold the player's lock. */
    private class ParkingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        val entered: CountDownLatch = CountDownLatch(1)
        val proceed: CountDownLatch = CountDownLatch(1)

        override fun pause() {
            inner.pause()
            entered.countDown()
            check(proceed.await(BOUND_SECONDS, TimeUnit.SECONDS)) { "test bug: the parked pause was never released" }
        }
    }

    @Test
    fun `listener calls return while another thread holds the lock inside an engine call and are applied afterwards`() {
        val inner = RecordingPlaybackEngine()
        val engine = ParkingEngine(inner)
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 50L), Dispatchers.Default)
        try {
            runBlocking { player.prepare(source) }
            player.play()
            val failure = AtomicReference<Throwable?>(null)
            val pauser = thread(name = "pauser") {
                try {
                    player.pause()
                } catch (cause: Throwable) {
                    failure.set(cause)
                }
            }
            assertTrue(engine.entered.await(BOUND_SECONDS, TimeUnit.SECONDS), "the pause never reached the engine")
            val listener: PlaybackEngineListener = checkNotNull(inner.listener)
            val reporterDone = CountDownLatch(1)
            val reporter = thread(name = "reporter") {
                listener.onBufferingChanged(true)
                listener.onCompleted()
                listener.onBufferingChanged(false)
                reporterDone.countDown()
            }
            val returnedWhileLockHeld: Boolean = reporterDone.await(BOUND_SECONDS, TimeUnit.SECONDS)
            // Open the pause whatever happened, so a failing run does not leave threads behind.
            engine.proceed.countDown()
            pauser.join(BOUND_SECONDS * 1_000L)
            reporter.join(BOUND_SECONDS * 1_000L)
            assertTrue(returnedWhileLockHeld, "a listener call waited for the thread that holds the player's lock")
            assertEquals(null, failure.get(), "the parked pause failed")
            // Control: the three reports were not dropped, they ran after the pause: it paused, then the completion ended it.
            assertIs<PlayerState.Completed>(player.stateFlow.value, "the completion reported during the pause was lost")
            assertEquals(false, player.isBufferingFlow.value)
        } finally {
            engine.proceed.countDown()
            player.release()
        }
    }

    private companion object {
        const val BOUND_SECONDS: Long = 20L
    }
}
