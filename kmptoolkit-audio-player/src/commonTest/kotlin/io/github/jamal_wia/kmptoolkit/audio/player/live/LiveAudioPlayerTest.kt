@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.audio.player.testing.FakeLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.testing.ScriptedLiveOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** 8 kHz mono: 8 frames are one millisecond. Room for 80 frames, playback from 16. */
private fun config(underrun: UnderrunPolicy = UnderrunPolicy.PLAY_SILENCE): LivePlaybackConfig = LivePlaybackConfig(
    format = LiveAudioFormat(8_000, 1),
    bufferCapacity = 10.milliseconds,
    startThreshold = 2.milliseconds,
    underrun = underrun,
)

private fun ramp(from: Int, count: Int): FloatArray = FloatArray(count) { (from + it) / 1_000f }

private fun TestScope.events(player: LiveAudioPlayer): List<LivePlaybackEvent> {
    val events: MutableList<LivePlaybackEvent> = mutableListOf()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.events.collect { events += it } }
    return events
}

private val OK: LiveResult<Unit> = LiveResult.Success(Unit)

class LiveAudioPlayerTest {
    @Test
    fun aStereoWriteCountsSamplesAndBytesSoThatOffsetsAddUp() {
        val player = FakeLiveAudioPlayer(
            LivePlaybackConfig(
                LiveAudioFormat(8_000, 2),
                bufferCapacity = 10.milliseconds,
                startThreshold = 2.milliseconds,
            ),
        )

        assertEquals(LiveResult.Success(20), player.write(ramp(0, 20)))
        assertEquals(LiveResult.Success(40), player.writePcm16(ByteArray(40)))
        assertEquals(20L, player.bufferedFrames.value)
    }

    @Test
    fun useReleasesThePlayerAndItsResultsAnswerWithoutAWhen() {
        val player = FakeLiveAudioPlayer(config())

        player.use { assertTrue(it.start().isSuccess) }

        assertEquals(LivePlaybackState.Released, player.state.value)
        assertEquals(LivePlaybackError.AlreadyReleased, player.start().errorOrNull())
        assertEquals(null, player.write(ramp(0, 1)).getOrNull())
    }

    @Test
    fun pcm16BytesPlayAsTheSamplesTheyEncode() {
        val player = FakeLiveAudioPlayer(config())
        assertEquals(OK, player.start())
        val bytes = byteArrayOf(0x00, 0x40, 0x00, 0x80.toByte())

        player.writePcm16(ByteArray(0))
        repeat(8) { player.writePcm16(bytes) }

        assertContentEquals(floatArrayOf(0.5f, -1f), player.output.pull(2))
    }

    @Test
    fun aFlushBetweenReservingAndQueueingLeavesNothingBuffered() {
        lateinit var player: DefaultLiveAudioPlayer
        player = DefaultLiveAudioPlayer(ScriptedLiveOutput(), config(), EmptyCoroutineContext) { sent ->
            if (!sent) assertEquals(OK, player.flush())
        }
        assertEquals(LiveResult.Success(40), player.write(ramp(0, 40)))
        assertEquals(0L, player.bufferedFrames.value)
    }

    @Test
    fun aFlushOfAPartlyPlayedBlockCountsEachFrameOnce() {
        val output = ScriptedLiveOutput()
        lateinit var player: DefaultLiveAudioPlayer
        var armed = false
        var played = FloatArray(0)
        player = DefaultLiveAudioPlayer(output, config(), EmptyCoroutineContext) { sent ->
            if (sent && armed) {
                // The callback takes the first block and part of the new one, then the app drops the rest.
                played = output.pull(20)
                assertEquals(OK, player.flush())
            }
        }
        assertEquals(OK, player.start())
        player.write(ramp(0, 16))
        armed = true
        player.write(ramp(100, 40))
        assertContentEquals(ramp(0, 16) + ramp(100, 4), played)
        assertEquals(0L, player.bufferedFrames.value)
        assertContentEquals(FloatArray(20), output.pull(20))
    }

    @Test
    fun writingNeverExceedsTheCapacity() {
        val player = FakeLiveAudioPlayer(config())
        assertEquals(LiveResult.Success(60), player.write(ramp(0, 60)))
        assertEquals(LiveResult.Success(20), player.write(ramp(60, 60)))
        assertEquals(LiveResult.Success(0), player.write(ramp(80, 1)))
        assertEquals(80, player.bufferedFrames.value)
    }

    @Test
    fun playbackStartsAtTheThresholdAndPlaysInOrder() {
        val player = FakeLiveAudioPlayer(config())
        assertEquals(OK, player.start())
        player.write(ramp(0, 15))
        assertEquals(LivePlaybackState.Buffering, player.state.value)
        assertContentEquals(FloatArray(10), player.output.pull(10))
        player.write(ramp(15, 5))
        assertEquals(LivePlaybackState.Playing, player.state.value)
        assertContentEquals(ramp(0, 12), player.output.pull(12))
        assertContentEquals(ramp(12, 8), player.output.pull(8))
        assertEquals(0, player.bufferedFrames.value)
    }

    @Test
    fun anUnderrunIsCountedAtTheExactPull() = runTest {
        val player = FakeLiveAudioPlayer(config())
        val events: List<LivePlaybackEvent> = events(player)
        player.write(ramp(0, 20))
        player.start()
        assertContentEquals(ramp(0, 20) + FloatArray(12), player.output.pull(32))
        val underrun: LivePlaybackEvent.Underrun = assertIs(events.single())
        assertEquals(20L to 12L, underrun.position to underrun.frames)
        assertEquals(LivePlaybackState.Playing, player.state.value)
    }

    @Test
    fun theOtherUnderrunPolicyWaitsForTheThresholdAgain() {
        val player = FakeLiveAudioPlayer(config(UnderrunPolicy.PAUSE_UNTIL_THRESHOLD))
        player.write(ramp(0, 16))
        player.start()
        player.output.pull(20)
        assertEquals(LivePlaybackState.Buffering, player.state.value)
        player.write(ramp(16, 8))
        assertContentEquals(FloatArray(4), player.output.pull(4))
        player.write(ramp(24, 8))
        assertContentEquals(ramp(16, 4), player.output.pull(4))
    }

    @Test
    fun pauseAndResumeKeepTheQueue() {
        val player = FakeLiveAudioPlayer(config())
        player.write(ramp(0, 30))
        player.start()
        player.output.pull(10)
        assertEquals(OK, player.pause())
        assertContentEquals(FloatArray(5), player.output.pull(5))
        assertEquals(OK, player.resume())
        assertContentEquals(ramp(10, 20), player.output.pull(20))
    }

    @Test
    fun flushDropsEverythingQueuedAlsoAPartlyPlayedBlock() {
        val player = FakeLiveAudioPlayer(config())
        player.write(ramp(0, 30))
        player.write(ramp(30, 30))
        player.start()
        player.output.pull(10)
        assertEquals(OK, player.flush())
        assertEquals(0, player.bufferedFrames.value)
        assertEquals(1, player.output.flushCount)
        player.write(ramp(100, 20))
        assertContentEquals(ramp(100, 20), player.output.pull(20))
    }

    @Test
    fun drainPlaysWhatIsQueuedAndThenEnds() = runTest {
        val player = FakeLiveAudioPlayer(config())
        val gate = CompletableDeferred<Unit>()
        player.output.drainGate = gate
        player.write(ramp(0, 16))
        player.start()
        val drained = async(UnconfinedTestDispatcher(testScheduler)) { player.drain() }
        assertEquals(LivePlaybackState.Draining, player.state.value)
        assertIs<LiveResult.Failure>(player.write(ramp(0, 1)))
        player.output.pull(16)
        testScheduler.runCurrent()
        assertFalse(drained.isCompleted)
        gate.complete(Unit)
        assertEquals(OK, drained.await())
        assertEquals(LivePlaybackState.Ended, player.state.value)
    }

    @Test
    fun writeAllWaitsForRoom() = runTest {
        val player = FakeLiveAudioPlayer(config())
        player.start()
        val writing = async(UnconfinedTestDispatcher(testScheduler)) { player.writeAll(ramp(0, 100)) }
        assertFalse(writing.isCompleted)
        assertContentEquals(ramp(0, 30), player.output.pull(30))
        testScheduler.runCurrent()
        assertEquals(OK, writing.await())
        assertContentEquals(ramp(30, 70), player.output.pull(70))
    }

    @Test
    fun anInterruptionPausesAndNeverResumesByItself() = runTest {
        val player = FakeLiveAudioPlayer(config())
        val events: List<LivePlaybackEvent> = events(player)
        player.write(ramp(0, 16))
        player.start()
        player.output.simulateInterruption()
        assertEquals(LivePlaybackState.Paused, player.state.value)
        player.output.simulateInterruptionEnd(shouldResume = true)
        assertEquals(LivePlaybackState.Paused, player.state.value)
        assertFalse(assertIs<LivePlaybackEvent.InterruptionEnded>(events.last()).resumed)
    }

    @Test
    fun anInterruptionEndsADrainThatIsWaiting() = runTest {
        val player = FakeLiveAudioPlayer(config())
        val events: List<LivePlaybackEvent> = events(player)
        player.write(ramp(0, 30))
        player.start()
        // Waiting for the queue, which an interrupted output no longer takes.
        val queued = async(UnconfinedTestDispatcher(testScheduler)) { player.drain() }
        player.output.simulateInterruption()
        assertEquals(LiveResult.Failure(LivePlaybackError.IllegalState(LivePlaybackState.Paused)), queued.await())
        assertIs<LivePlaybackEvent.Interrupted>(events.last())
        assertContentEquals(FloatArray(8), player.output.pull(8))
        assertEquals(30L, player.bufferedFrames.value)
    }

    @Test
    fun anInterruptionEndsAPlatformDrainThatNeverReturns() = runTest {
        val player = FakeLiveAudioPlayer(config())
        player.output.drainGate = CompletableDeferred()
        player.write(ramp(0, 30))
        player.start()
        val drained = async(UnconfinedTestDispatcher(testScheduler)) { player.drain() }
        player.output.pull(30)
        assertFalse(drained.isCompleted)
        player.output.simulateInterruption()
        testScheduler.runCurrent()
        assertEquals(LiveResult.Failure(LivePlaybackError.IllegalState(LivePlaybackState.Paused)), drained.await())
    }

    @Test
    fun failureAndReleaseAreTypedAndReleaseIsIdempotent() {
        val player = FakeLiveAudioPlayer(config())
        player.output.openFailure = LivePlaybackError.OutputUnavailable(5)
        assertEquals(LiveResult.Failure(LivePlaybackError.OutputUnavailable(5)), player.start())
        assertEquals(LivePlaybackState.Idle, player.state.value)
        player.start()
        player.output.simulateFailure(LivePlaybackError.OutputUnavailable(1))
        assertEquals(LiveResult.Failure(LivePlaybackError.OutputUnavailable(1)), player.write(ramp(0, 1)))
        player.release()
        player.release()
        assertEquals(1, player.output.closeCount)
        assertEquals(LiveResult.Failure(LivePlaybackError.AlreadyReleased), player.start())
        assertTrue(player.bufferedFrames.value == 0L)
    }
}
