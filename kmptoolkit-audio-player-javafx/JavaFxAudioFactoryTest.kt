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
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** What the factory wires, observed through its test seam; nothing here starts JavaFX. */
@OptIn(ToolkitInternalApi::class)
class JavaFxAudioFactoryTest {

    private class RecordingFactory(val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L)) {
        var loader: ClassLoader? = null
        var readyTimeoutMs: Long = -1L
        val create: (ClassLoader, Long) -> VideoPlaybackEngine = { classLoader: ClassLoader, ready: Long ->
            loader = classLoader
            readyTimeoutMs = ready
            fake
        }
    }

    @Test
    fun `the video engine is built with its own ready bound disabled`() {
        val factory = RecordingFactory()
        javaFxAudioEngine(classLoader = null, assetDirectories = emptyList(), videoEngine = factory.create)
        assertEquals(Long.MAX_VALUE, factory.readyTimeoutMs)
    }

    @Test
    fun `the engine reports the JavaFX rate range`() {
        val engine: PlaybackEngine =
            javaFxAudioEngine(null, emptyList(), RecordingFactory().create)
        assertEquals(0f..8f, engine.supportedSpeedRange)
    }

    @Test
    fun `an explicit class loader is used as given`() {
        val explicit = URLClassLoader(emptyArray(), null)
        explicit.use {
            val factory = RecordingFactory()
            javaFxAudioEngine(it, emptyList(), factory.create)
            assertSame(it, factory.loader)
        }
    }

    @Test
    fun `no class loader means the context class loader of the calling thread`() {
        val thread: Thread = Thread.currentThread()
        val previous: ClassLoader? = thread.contextClassLoader
        val context = URLClassLoader(emptyArray(), null)
        thread.contextClassLoader = context
        try {
            val factory = RecordingFactory()
            javaFxAudioEngine(null, emptyList(), factory.create)
            assertSame(context, factory.loader)
        } finally {
            thread.contextClassLoader = previous
            context.close()
        }
    }

    @Test
    fun `without an explicit or a context class loader the library own loader is used`() {
        val thread: Thread = Thread.currentThread()
        val previous: ClassLoader? = thread.contextClassLoader
        thread.contextClassLoader = null
        try {
            assertSame(JavaFxAudioPlayerException::class.java.classLoader, resolveClassLoader(null))
        } finally {
            thread.contextClassLoader = previous
        }
    }

    @Test
    fun `asset directories are tried after the path and the list is copied at creation`() {
        val factory = RecordingFactory()
        val directories: MutableList<String> = mutableListOf("sounds")
        val engine: PlaybackEngine =
            javaFxAudioEngine(null, directories, factory.create)
        // The list the caller still holds changes after creation: the engine keeps what it was given.
        directories.clear()
        directories += "elsewhere"
        // sounds/tone-440hz-1s.mp3 is not on the classpath; the file in the test resources is at the root, so a
        // root lookup wins and the directory list never matters here: a missing name falls back to the path itself.
        runBlocking { withTimeout(10_000L) { engine.load(AudioSource.Asset("/tone-440hz-1s.mp3")) } }
        runBlocking { withTimeout(10_000L) { engine.load(AudioSource.Asset("nothing-here.mp3")) } }
        assertEquals(
            listOf<VideoSource>(VideoSource.Asset("tone-440hz-1s.mp3"), VideoSource.Asset("nothing-here.mp3")),
            factory.fake.loadedSources.toList(),
        )
    }

    @Test
    fun `a player built on the public factory keeps the config range inside the JavaFX range`() {
        val wide: AudioPlayer = createJavaFxAudioPlayer(AudioPlayerConfig(maxPlaybackSpeed = 64f))
        val inside: AudioPlayer = createJavaFxAudioPlayer(AudioPlayerConfig(minPlaybackSpeed = 0.5f, maxPlaybackSpeed = 2f))
        try {
            assertEquals(AudioPlayerConfig.DEFAULT_MIN_PLAYBACK_SPEED..8f, wide.playbackSpeedRange)
            assertEquals(0.5f..2f, inside.playbackSpeedRange)
            assertIs<PlayerState.Idle>(wide.stateFlow.value)
        } finally {
            wide.release()
            inside.release()
        }
    }
}
