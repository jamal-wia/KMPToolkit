package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

/** Value semantics of the plain classes: [AudioSource] kinds and [AudioPlayerConfig] (PLAN 3.2). */
class AudioSourceAndConfigValueTest {

    @Test
    fun sourcesWithTheSamePayloadAreEqualAndHashAlike() {
        assertEquals(AudioSource.Asset("a.mp3"), AudioSource.Asset("a.mp3"))
        assertEquals(AudioSource.File("/a.mp3"), AudioSource.File("/a.mp3"))
        assertEquals(AudioSource.Remote("https://x/a.mp3"), AudioSource.Remote("https://x/a.mp3"))
        assertEquals(AudioSource.Asset("a.mp3").hashCode(), AudioSource.Asset("a.mp3").hashCode())
        assertEquals(AudioSource.File("/a.mp3").hashCode(), AudioSource.File("/a.mp3").hashCode())
        assertEquals(AudioSource.Remote("u").hashCode(), AudioSource.Remote("u").hashCode())
    }

    @Test
    fun sourcesWithDifferentPayloadOrKindAreNotEqual() {
        assertNotEquals<AudioSource>(AudioSource.Asset("a"), AudioSource.Asset("b"))
        assertNotEquals<AudioSource>(AudioSource.File("a"), AudioSource.File("b"))
        assertNotEquals<AudioSource>(AudioSource.Remote("a"), AudioSource.Remote("b"))
        // Same text, different kind: never equal.
        assertNotEquals<AudioSource>(AudioSource.Asset("a"), AudioSource.File("a"))
        assertNotEquals<AudioSource>(AudioSource.File("a"), AudioSource.Remote("a"))
        assertNotEquals<AudioSource>(AudioSource.Asset("a"), AudioSource.Remote("a"))
    }

    @Test
    fun sourceToStringNamesKindAndPayload() {
        assertEquals("Asset(path=sounds/chime.mp3)", AudioSource.Asset("sounds/chime.mp3").toString())
        assertEquals("File(path=/tmp/a.m4a)", AudioSource.File("/tmp/a.m4a").toString())
        assertEquals("Remote(url=https://x/a.mp3)", AudioSource.Remote("https://x/a.mp3").toString())
    }

    @Test
    fun configWithTheSameValuesIsEqualAndHashesAlike() {
        val a = AudioPlayerConfig(positionUpdateIntervalMs = 50L, minPlaybackSpeed = 0.5f, maxPlaybackSpeed = 2f)
        val b = AudioPlayerConfig(positionUpdateIntervalMs = 50L, minPlaybackSpeed = 0.5f, maxPlaybackSpeed = 2f)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(AudioPlayerConfig(), AudioPlayerConfig())
        assertEquals(AudioPlayerConfig().hashCode(), AudioPlayerConfig().hashCode())
    }

    @Test
    fun configDiffersInEveryProperty() {
        val base = AudioPlayerConfig()
        assertNotEquals(base, AudioPlayerConfig(positionUpdateIntervalMs = 101L))
        assertNotEquals(base, AudioPlayerConfig(minPlaybackSpeed = 0.5f))
        assertNotEquals(base, AudioPlayerConfig(maxPlaybackSpeed = 4f))
        assertNotEquals(base, AudioPlayerConfig(loadTimeout = 31.seconds))
    }

    @Test
    fun configToStringListsTheProperties() {
        assertEquals(
            "AudioPlayerConfig(positionUpdateIntervalMs=100, minPlaybackSpeed=0.25, maxPlaybackSpeed=3.0, loadTimeout=30s)",
            AudioPlayerConfig().toString(),
        )
    }
}
