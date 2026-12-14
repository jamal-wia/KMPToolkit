package io.github.jamal_wia.kmptoolkit.audio.player.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The bounds and equality of the public value types of the live player. */
class LiveValueTypesTest {

    private val format: LiveAudioFormat = LiveAudioFormat(16_000, 1)

    private fun rejected(block: () -> Unit) {
        assertFailsWith<IllegalArgumentException> { block() }
    }

    @Test
    fun formatBounds() {
        rejected { LiveAudioFormat(7_999, 1) }
        LiveAudioFormat(8_000, 1)
        LiveAudioFormat(192_000, 8)
        rejected { LiveAudioFormat(192_001, 1) }
        rejected { LiveAudioFormat(16_000, 0) }
        rejected { LiveAudioFormat(16_000, 9) }
    }

    @Test
    fun configBounds() {
        rejected { LivePlaybackConfig(format, bufferCapacity = Duration.ZERO, startThreshold = Duration.ZERO) }
        rejected { LivePlaybackConfig(format, startThreshold = (-1).milliseconds) }
        rejected { LivePlaybackConfig(format, bufferCapacity = 1.seconds, startThreshold = 1001.milliseconds) }
        LivePlaybackConfig(format, bufferCapacity = 1.seconds, startThreshold = 1.seconds)
        rejected { LivePlaybackConfig(format, volume = -0.1f) }
        rejected { LivePlaybackConfig(format, volume = 1.1f) }
        rejected { LivePlaybackConfig(format, volume = Float.NaN) }
    }

    @Test
    fun equalityCoversEveryField() {
        fun config(
            audio: LiveAudioFormat = format,
            capacity: Duration = 2.seconds,
            threshold: Duration = 100.milliseconds,
            usage: LivePlaybackUsage = LivePlaybackUsage.Media,
            underrun: UnderrunPolicy = UnderrunPolicy.PlaySilence,
            volume: Float = 1f,
        ): LivePlaybackConfig = LivePlaybackConfig(audio, capacity, threshold, usage, underrun, volume)
        assertEquals(config(), config())
        assertEquals(config().hashCode(), config().hashCode())
        val variants: List<LivePlaybackConfig> = listOf(
            config(audio = LiveAudioFormat(8_000, 1)),
            config(audio = LiveAudioFormat(16_000, 2)),
            config(capacity = 3.seconds),
            config(threshold = 1.milliseconds),
            config(usage = LivePlaybackUsage.VoiceCommunication),
            config(underrun = UnderrunPolicy.PauseUntilThreshold),
            config(volume = 0.5f),
        )
        for (variant: LivePlaybackConfig in variants) {
            assertNotEquals(config(), variant)
            assertNotEquals(config().toString(), variant.toString())
        }
    }
}
