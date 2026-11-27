package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 4, `contract-lawyer`: the extreme but valid values of the documented configuration, volume and speed.
 *
 * Sentences: `AudioPlayerConfig` "positionUpdateIntervalMs ... Must be positive", "loadTimeout ... Must be positive;
 * Duration.INFINITE disables the bound"; `setVolume` "clamped into 0f..1f (Float.NaN is ignored, -0f becomes 0f)"; `setPlaybackSpeed`
 * "Infinities clamp to the range ends. Float.NaN names no rate and is ignored"; `PlaybackEngine.setVolume` "Must not throw" and the
 * engine receives "the effective volume (0f while muted)".
 */
class AudioPlayerExtremesAdvP4Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/x.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine, config: AudioPlayerConfig): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    @Test
    fun `the largest valid poll interval never ticks and the player still plays pauses and releases`() = runTest(timeout = 60.seconds) {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = Long.MAX_VALUE))
        player.prepare(source)
        player.play()
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        val readsAtPlay: Int = engine.positionReads
        engine.position = 5_000L
        advanceTimeBy(1.days.inWholeMilliseconds)
        runCurrent()
        assertEquals(readsAtPlay, engine.positionReads, "a poll fired within a day of a Long.MAX_VALUE ms interval")
        player.pause()
        assertEquals(PlayerState.Paused(10_000L, 5_000L), player.stateFlow.value)
        assertEquals(5_000L, player.playbackPositionFlow.value)
        player.release()
        assertEquals(1, engine.disposeCount)
    }

    @Test
    fun `a one nanosecond deadline lets an instant load settle and times a slow one out with that exact bound`() = runTest(timeout = 60.seconds) {
        val tiny: Duration = 1.nanoseconds
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = tiny))
        player.prepare(source)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "an instant load must beat any positive deadline")
        engine.loadDelayMs = 5L
        player.prepare(source)
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        val cause: Throwable = state.cause
        assertIs<AudioPlayerLoadTimeoutException>(cause)
        assertEquals(tiny, cause.timeout)
        assertEquals(0, engine.activeLoads)
        player.release()
    }

    @Test
    fun `a deadline of centuries never fires and a load of many days settles`() = runTest(timeout = 60.seconds) {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = 400.days.inWholeMilliseconds }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = (Long.MAX_VALUE / 4).milliseconds))
        val loading: Job = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).launch { player.prepare(source) }
        runCurrent()
        advanceTimeBy(399.days.inWholeMilliseconds)
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value, "a deadline of centuries fired")
        advanceTimeBy(1.days.inWholeMilliseconds + 1L)
        runCurrent()
        assertTrue(loading.isCompleted)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        loading.cancel()
        player.release()
    }

    @Test
    fun `every extreme volume and speed reaches the flows and the engine with the documented bits`() = runTest(timeout = 60.seconds) {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        player.prepare(source)
        player.play()
        val volumes: List<Float> = listOf(
            Float.NaN, -0f, 0f, -Float.MIN_VALUE, Float.MIN_VALUE, 0.5f, 1f, Math1.nextAboveOne, Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY, Float.MAX_VALUE, -Float.MAX_VALUE, 0.25f,
        )
        var expected: Float = 1f
        for (volume in volumes) {
            val pushesBefore: Int = engine.volumePushes.size
            player.setVolume(volume)
            if (!volume.isNaN()) expected = volume.coerceIn(0f, 1f) + 0f
            assertEquals(expected.toRawBits(), player.volumeFlow.value.toRawBits(), "volume $volume: the flow holds bits ${player.volumeFlow.value.toRawBits()}")
            if (volume.isNaN()) {
                assertEquals(pushesBefore, engine.volumePushes.size, "NaN is ignored: nothing may reach the engine")
            } else {
                assertEquals(expected.toRawBits(), engine.appliedVolume.toRawBits(), "volume $volume: the engine got bits ${engine.appliedVolume.toRawBits()}")
            }
        }
        player.setVolume(0.7f)
        player.setMuted(true)
        assertEquals(0, engine.appliedVolume.toRawBits(), "muted: the engine gets +0f")
        for (volume in volumes) {
            player.setVolume(volume)
            assertEquals(0, engine.appliedVolume.toRawBits(), "muted, volume $volume: the engine must still get +0f")
        }
        player.setMuted(false)
        assertEquals(player.volumeFlow.value.toRawBits(), engine.appliedVolume.toRawBits(), "unmuting restores the kept volume")

        val range: ClosedFloatingPointRange<Float> = player.playbackSpeedRange
        var rate: Float = player.playbackSpeedFlow.value
        for (speed in listOf(Float.NaN, -0f, 0f, -1f, Float.MIN_VALUE, 1.5f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MAX_VALUE, -Float.MAX_VALUE)) {
            player.setPlaybackSpeed(speed)
            if (!speed.isNaN()) rate = speed.coerceIn(range.start, range.endInclusive)
            assertEquals(rate.toRawBits(), player.playbackSpeedFlow.value.toRawBits(), "speed $speed")
            assertEquals(rate.toRawBits(), engine.appliedSpeed.toRawBits(), "speed $speed reached the playing engine")
            assertTrue(player.playbackSpeedFlow.value in range, "speed $speed left the range")
        }
        player.release()
    }

    private object Math1 {
        val nextAboveOne: Float = Float.fromBits(1f.toRawBits() + 1)
    }
}
