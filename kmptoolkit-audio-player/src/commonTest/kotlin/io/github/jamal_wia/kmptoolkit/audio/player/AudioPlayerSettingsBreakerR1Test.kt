package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 1 of group grp-b (ticket 7.0.0): boundary values of the player-owned settings (PLAN 3.2, 3.2.1, 5.3
 * "Settings are the player's"), RepeatMode.One racing a seek at the end (2.8 with 5.3 "RepeatMode in completion"), and
 * the value semantics of the plain classes (3.2, 6.1 `AudioSourceAndConfigValueTest`).
 */
class AudioPlayerSettingsBreakerR1Test {

    private fun TestScope.newPlayer(engine: PlaybackEngine, config: AudioPlayerConfig = AudioPlayerConfig()): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    private fun Float.isPositiveZero(): Boolean = this == 0f && (1f / this) > 0f

    @Test
    fun `volume boundaries clamp - a negative subnormal becomes positive zero and mute folds into the engine only`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.setVolume(-Float.MIN_VALUE)
            assertTrue(player.volumeFlow.value.isPositiveZero(), "-MIN_VALUE -> +0f, was ${player.volumeFlow.value}")
            assertTrue(engine.appliedVolume.isPositiveZero(), "the engine gets +0f, was ${engine.appliedVolume}")
            player.setVolume(Float.MIN_VALUE)
            assertEquals(Float.MIN_VALUE, player.volumeFlow.value, "a positive subnormal is a valid volume")
            player.setVolume(Float.POSITIVE_INFINITY)
            assertEquals(1f, player.volumeFlow.value)
            player.setVolume(Float.NEGATIVE_INFINITY)
            assertTrue(player.volumeFlow.value.isPositiveZero())
            player.setVolume(0.3f)
            player.setVolume(Float.fromBits(0x7fc00001)) // a NaN with a payload
            assertEquals(0.3f, player.volumeFlow.value, "every NaN is ignored")
            assertEquals(0.3f, engine.appliedVolume)
            player.setMuted(true)
            assertEquals(0.3f, player.volumeFlow.value, "mute keeps the volume")
            assertTrue(engine.appliedVolume.isPositiveZero(), "muted output is 0f")
            player.setVolume(0.8f)
            assertTrue(engine.appliedVolume.isPositiveZero(), "a volume change while muted stays silent on the engine")
            player.setMuted(false)
            assertEquals(0.8f, engine.appliedVolume, "unmuting restores the latest volume")
        } finally {
            player.release()
        }
    }

    @Test
    fun `speed boundaries clamp into the range and NaN keeps the rate`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.play()
            player.setPlaybackSpeed(-0f)
            assertEquals(0.25f, player.playbackSpeedFlow.value)
            player.setPlaybackSpeed(Float.NEGATIVE_INFINITY)
            assertEquals(0.25f, player.playbackSpeedFlow.value)
            player.setPlaybackSpeed(Float.POSITIVE_INFINITY)
            assertEquals(3f, player.playbackSpeedFlow.value)
            assertEquals(3f, engine.appliedSpeed, "applied while playing")
            player.setPlaybackSpeed(Float.NaN)
            assertEquals(3f, player.playbackSpeedFlow.value)
            assertEquals(3f, engine.appliedSpeed)
        } finally {
            player.release()
        }
    }

    @Test
    fun `an engine range above the configured one collapses to its lower bound and the rate starts there`() = runTest {
        val engine = RecordingPlaybackEngine(supportedSpeedRange = 4f..8f)
        val player: AudioPlayer = newPlayer(engine)
        try {
            assertEquals(4f..4f, player.playbackSpeedRange)
            assertEquals(4f, player.playbackSpeedFlow.value)
            player.prepare(AudioSource.Asset("a.mp3"))
            assertEquals(4f, engine.appliedSpeed, "the clamped initial rate reaches the engine before Ready")
            player.setPlaybackSpeed(1f)
            assertEquals(4f, player.playbackSpeedFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `an engine range that only touches the configured one collapses to the shared point`() = runTest {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine(supportedSpeedRange = 0.01f..0.25f))
        try {
            assertEquals(0.25f..0.25f, player.playbackSpeedRange)
            assertEquals(0.25f, player.playbackSpeedFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `under One a completion that raced a seek is stale - the seek wins and nothing rewinds`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L)
        var seekHook: ((Long) -> Unit)? = null
        val hooked: PlaybackEngine = object : PlaybackEngine by engine {
            override fun seekTo(positionMs: Long) {
                engine.seekTo(positionMs)
                seekHook?.invoke(positionMs)
            }
        }
        val player: AudioPlayer = newPlayer(hooked, AudioPlayerConfig(loadTimeout = Duration.INFINITE))
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.play()
            engine.position = 10_000L
            val listener: PlaybackEngineListener = requireNotNull(engine.listener)
            val startsBefore: Int = engine.started
            // The platform hit the end just as the seek was applied (the engine's thread reports from inside the
            // seek call): stamped before the seek's epoch bump, handled after the seek, with the mode already One.
            player.setRepeatMode(RepeatMode.One)
            seekHook = { target: Long -> if (target == 3_000L) listener.onCompleted() }
            player.seekTo(3_000L)
            assertEquals(PlayerState.Playing(10_000L, 3_000L), player.stateFlow.value)
            assertEquals(listOf(3_000L), engine.seekTargets, "the stale completion must not rewind to 0")
            assertEquals(startsBefore + 1, engine.started, "a stale completion while playing re-asserts start once")
        } finally {
            player.release()
        }
    }

    @Test
    fun `plain classes compare by kind and value and equal values hash equally`() {
        assertNotEquals<AudioSource>(AudioSource.Asset("x"), AudioSource.File("x"))
        assertNotEquals<AudioSource>(AudioSource.File("x"), AudioSource.Remote("x"))
        assertNotEquals<AudioSource>(AudioSource.Remote("x"), AudioSource.Asset("x"))
        assertEquals(AudioSource.Remote("x").hashCode(), AudioSource.Remote("x").hashCode())
        val a = AudioPlayerConfig(loadTimeout = Duration.INFINITE)
        val b = AudioPlayerConfig(loadTimeout = Duration.INFINITE)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(AudioPlayerConfig(loadTimeout = 30.seconds), AudioPlayerConfig(loadTimeout = 31.seconds))
        assertEquals(AudioPlayerConfig(), AudioPlayerConfig(loadTimeout = 30.seconds), "the default is 30 s")
        assertNotEquals(AudioPlayerConfig(minPlaybackSpeed = 0.5f), AudioPlayerConfig())
        assertTrue("loadTimeout=" in AudioPlayerConfig().toString())
    }
}
