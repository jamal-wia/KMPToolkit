package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The JavaFX wrapper through its seam. AudioPlayerConfig / PlaybackEngine.setSpeed: "The caller has already clamped
 * speed into the player's speed range", which is the configured range intersected with JavaFX's `0..8`, pinned to the
 * nearest rate of the engine when the two do not meet.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JavaFxSeamSpeedAdvB9Test {

    private class Video(val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L)) :
        VideoPlaybackEngine by fake {
        val speeds: MutableList<Float> = mutableListOf()

        override fun setSpeed(speed: Float) {
            speeds += speed
            fake.setSpeed(speed)
        }
    }

    @Test
    fun `the video engine only ever receives a rate inside both ranges`() = runTest {
        val cases: List<Pair<ClosedFloatingPointRange<Float>, ClosedFloatingPointRange<Float>>> = listOf(
            10f..20f to 8f..8f,
            0.001f..64f to 0.001f..8f,
            8f..9f to 8f..8f,
            0.5f..2f to 0.5f..2f,
        )
        val requests: List<Float> = listOf(Float.NaN, -1f, 0f, 1f, 7.5f, 1e9f, Float.POSITIVE_INFINITY)
        for ((configured, expected) in cases) {
            val video = Video()
            val player: AudioPlayer = createAudioPlayer(
                engine = javaFxAudioEngine(null, emptyList()) { _: ClassLoader, _: Long -> video },
                config = AudioPlayerConfig(
                    minPlaybackSpeed = configured.start,
                    maxPlaybackSpeed = configured.endInclusive,
                ),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            assertEquals(expected, player.playbackSpeedRange, "$configured")
            player.prepare(AudioSource.File("/clip"))
            assertIs<PlayerState.Ready>(player.stateFlow.value, "$configured")
            player.play()
            for (request: Float in requests) {
                player.setPlaybackSpeed(request)
                runCurrent()
            }
            assertTrue(video.speeds.size >= requests.size - 1, "control: rates reached the engine: ${video.speeds}")
            assertTrue(video.speeds.all { it in expected }, "$configured: ${video.speeds}")
            player.release()
        }
    }
}
