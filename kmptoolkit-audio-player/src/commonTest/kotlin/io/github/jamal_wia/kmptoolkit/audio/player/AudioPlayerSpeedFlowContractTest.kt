package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** The speed range rule of PLAN 3.2.1 and the clamping of `setPlaybackSpeed`; the flow replaces `playbackSpeed`. */
class AudioPlayerSpeedFlowContractTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(
        engine: RecordingPlaybackEngine = RecordingPlaybackEngine(),
        config: AudioPlayerConfig = AudioPlayerConfig(),
    ): AudioPlayer = createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    private fun TestScope.rangeOf(engineRange: ClosedFloatingPointRange<Float>, config: AudioPlayerConfig = AudioPlayerConfig()): ClosedFloatingPointRange<Float> {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine(supportedSpeedRange = engineRange), config)
        try {
            return player.playbackSpeedRange
        } finally {
            player.release()
        }
    }

    @Test
    fun `an engine that accepts any rate leaves the configured range`() = runTest {
        assertEquals(0.25f..3.0f, rangeOf(0f..Float.POSITIVE_INFINITY))
        assertEquals(0.5f..2f, rangeOf(0f..Float.POSITIVE_INFINITY, AudioPlayerConfig(minPlaybackSpeed = 0.5f, maxPlaybackSpeed = 2f)))
    }

    @Test
    fun `the range is the intersection of the configured and the engine range`() = runTest {
        assertEquals(0.5f..2f, rangeOf(0.5f..2f))
        assertEquals(0.5f..3f, rangeOf(0.5f..8f), "engine lower bound wins below, config upper bound above")
        assertEquals(0.25f..1.5f, rangeOf(0f..1.5f))
        assertEquals(1f..1f, rangeOf(1f..1f), "a single-rate engine")
    }

    @Test
    fun `disjoint ranges collapse to the engine bound nearest the configured range`() = runTest {
        // Engine range entirely below the config range 0.25..3.
        assertEquals(0.1f..0.1f, rangeOf(0f..0.1f))
        // Entirely above.
        assertEquals(5f..5f, rangeOf(5f..8f))
    }

    @Test
    fun `an engine range with a NaN bound a negative bound or no values makes createAudioPlayer throw`() = runTest {
        val invalid: List<ClosedFloatingPointRange<Float>> = listOf(
            Float.NaN..1f,
            0f..Float.NaN,
            -1f..2f,
            0f..-0.5f,
            2f..1f,
            0f..0f,
            -0f..0f,
            Float.POSITIVE_INFINITY..Float.POSITIVE_INFINITY,
        )
        for (range: ClosedFloatingPointRange<Float> in invalid) {
            val engine = RecordingPlaybackEngine(supportedSpeedRange = range)
            assertFailsWith<IllegalArgumentException>("range $range") { newPlayer(engine) }
            assertNull(engine.listener, "range $range: the invalid engine must not be wired to a player")
        }
    }

    @Test
    fun `the initial rate is one clamped into the range`() = runTest {
        assertEquals(1f, newPlayer().also { }.playbackSpeedFlow.value)
        assertEquals(2f, newPlayer(config = AudioPlayerConfig(minPlaybackSpeed = 2f, maxPlaybackSpeed = 3f)).playbackSpeedFlow.value)
        assertEquals(0.5f, newPlayer(RecordingPlaybackEngine(supportedSpeedRange = 0.1f..0.5f)).playbackSpeedFlow.value)
        assertEquals(5f, newPlayer(RecordingPlaybackEngine(supportedSpeedRange = 5f..8f)).playbackSpeedFlow.value)
    }

    @Test
    fun `setPlaybackSpeed clamps into the range ignores NaN and clamps infinities`() = runTest {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine(supportedSpeedRange = 0.5f..2f))
        player.setPlaybackSpeed(1.5f)
        assertEquals(1.5f, player.playbackSpeedFlow.value)
        player.setPlaybackSpeed(10f)
        assertEquals(2f, player.playbackSpeedFlow.value, "the engine's upper bound wins over the config's 3.0")
        player.setPlaybackSpeed(0.01f)
        assertEquals(0.5f, player.playbackSpeedFlow.value)
        player.setPlaybackSpeed(1.25f)
        player.setPlaybackSpeed(Float.NaN)
        assertEquals(1.25f, player.playbackSpeedFlow.value, "NaN names no rate")
        player.setPlaybackSpeed(Float.POSITIVE_INFINITY)
        assertEquals(2f, player.playbackSpeedFlow.value)
        player.setPlaybackSpeed(Float.NEGATIVE_INFINITY)
        assertEquals(0.5f, player.playbackSpeedFlow.value)
        player.setPlaybackSpeed(0f)
        assertEquals(0.5f, player.playbackSpeedFlow.value)
        player.release()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `the deprecated playbackSpeed equals the flow value`() = runTest {
        val player: AudioPlayer = newPlayer()
        assertEquals(player.playbackSpeedFlow.value, player.playbackSpeed)
        player.setPlaybackSpeed(2.5f)
        assertEquals(2.5f, player.playbackSpeed)
        assertEquals(player.playbackSpeedFlow.value, player.playbackSpeed)
        player.release()
    }

    @Test
    fun `the rate survives prepare and unload and is applied to the engine`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.setPlaybackSpeed(1.75f)

        player.prepare(source)
        assertEquals(1.75f, player.playbackSpeedFlow.value)
        assertEquals(1.75f, engine.appliedSpeed, "the load gets the chosen rate before Ready")

        player.unload()
        assertEquals(1.75f, player.playbackSpeedFlow.value)
        player.prepare(AudioSource.File("/tmp/second.mp3"))
        assertEquals(1.75f, player.playbackSpeedFlow.value)
        assertEquals(1.75f, engine.appliedSpeed)
        player.release()
    }
}
