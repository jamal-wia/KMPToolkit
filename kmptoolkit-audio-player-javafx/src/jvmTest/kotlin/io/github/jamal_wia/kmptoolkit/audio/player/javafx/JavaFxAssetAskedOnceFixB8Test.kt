@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.io.FileNotFoundException
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * One asset load asks the application's class loader about a name once, in the bridge's abandonable lookup; the video
 * engine is answered from that. Contract: PlaybackEngine "load honors cancellation and returns promptly after it,
 * however long the platform's own work takes"; the bridge: cancelling `load` "ends it promptly even when the class
 * loader ignores interrupts". No JavaFX toolkit is started.
 */
class JavaFxAssetAskedOnceFixB8Test {

    private val gate = CountDownLatch(1)
    private val found = URI("file:/nowhere/clip.wav").toURL()

    /** Answers the first question about a name at once and stalls every later one, ignoring interrupts. */
    private inner class AnswersEachNameOnce(private val present: Set<String>) : ClassLoader(null) {
        val asked = MutableStateFlow<List<String>>(emptyList())
        val stalled = MutableStateFlow(false)

        override fun getResource(name: String): URL? {
            val again: Boolean = name in asked.value
            asked.update { it + name }
            if (!again) return if (name in present) found else null
            stalled.value = true
            while (true) {
                try {
                    check(gate.await(HANG_MS, TimeUnit.MILLISECONDS)) { "the test never opened the gate" }
                    return null
                } catch (ignored: InterruptedException) {
                    // A loader that ignores interrupts.
                }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        gate.countDown()
    }

    @Test
    fun `the answering loader repeats the recorded answer and passes every other name on`() {
        val delegate = AnswersEachNameOnce(present = setOf("other.wav"))
        val answers = AssetAnswers()
        val over: ClassLoader = answers.over(delegate)

        answers.record("clip.wav", found)
        assertSame(found, over.getResource("clip.wav"))
        assertSame(found, over.getResource("clip.wav"))
        assertSame(found, over.getResource("other.wav"), "another name is the delegate's")
        answers.record("gone.wav", null)
        assertNull(over.getResource("gone.wav"), "a recorded miss stays a miss")

        assertEquals(listOf("other.wav"), delegate.asked.value)
    }

    @Test
    fun `the video engine asking about the asset again does not reach the application loader`() {
        for ((path, directories, name) in listOf(
            Triple("clip.wav", emptyList(), "clip.wav"),
            Triple("/clip.wav", emptyList(), "clip.wav"),
            Triple("/clip.wav", listOf("/sounds/"), "sounds/clip.wav"),
        )) {
            val loader = AnswersEachNameOnce(present = setOf(name))
            val answers = AssetAnswers()
            val seen = MutableStateFlow<List<URL?>>(emptyList())
            val fake = FakeVideoPlaybackEngine(1_000L)
            val engine: PlaybackEngine = answeredJavaFxAudioEngine(loader, directories, answers) { raw: ClassLoader, _: Long ->
                val over: ClassLoader = answers.over(raw)
                // The question the JavaFX video engine asks in its load (resolveSourceUri).
                object : VideoPlaybackEngine by fake {
                    override suspend fun load(source: VideoSource) {
                        val asset: VideoSource.Asset = source as VideoSource.Asset
                        seen.update { it + over.getResource(asset.path.removePrefix("/")) }
                    }
                }
            }

            runBlocking { withTimeout(HANG_MS) { engine.load(AudioSource.Asset(path)) } }

            assertEquals(listOf<URL?>(found), seen.value, path)
            assertEquals(loader.asked.value.distinct(), loader.asked.value, "a name was asked twice for $path")
            assertFalse(loader.stalled.value, path)
        }
    }

    @Test
    fun `a missing asset ends the prepare of the public player after one question`() {
        val loader = AnswersEachNameOnce(present = emptySet())
        val player: AudioPlayer = createJavaFxAudioPlayer(config = AudioPlayerConfig(), classLoader = loader)
        try {
            val state: PlayerState = player.prepareBlocking(AudioSource.Asset("clip.wav"))

            assertIs<FileNotFoundException>(assertIs<PlayerState.Error>(state).cause)
            assertEquals(listOf("clip.wav"), loader.asked.value)
            assertFalse(loader.stalled.value)
        } finally {
            player.release()
        }
    }
}
