package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** What the factory wires, observed through its test seam; nothing here starts libVLC. */
class VlcAudioFactoryTest {

    private class RecordingFactory(val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L)) {
        var args: List<String>? = null
        var loader: ClassLoader? = null
        val create: (List<String>, ClassLoader) -> VideoPlaybackEngine = { vlcArgs: List<String>, classLoader: ClassLoader ->
            args = vlcArgs
            loader = classLoader
            fake
        }
    }

    @Test
    fun `the engine reports the libVLC rate range`() {
        val engine: PlaybackEngine = vlcjAudioEngine(emptyList(), null, emptyList(), RecordingFactory().create)
        assertEquals(0.03125f..32f, engine.supportedSpeedRange)
    }

    @Test
    fun `the libVLC arguments are copied at creation`() {
        val factory = RecordingFactory()
        val arguments: MutableList<String> = mutableListOf("--no-video-title-show")
        vlcjAudioEngine(arguments, null, emptyList(), factory.create)
        val handed: List<String>? = factory.args
        arguments.clear()
        assertEquals(listOf("--no-video-title-show"), handed)
        assertNotSame(arguments, handed)
    }

    @Test
    fun `an explicit class loader is used as given`() {
        URLClassLoader(emptyArray(), null).use { explicit: URLClassLoader ->
            val factory = RecordingFactory()
            vlcjAudioEngine(emptyList(), explicit, emptyList(), factory.create)
            assertSame(explicit, factory.loader)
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
            vlcjAudioEngine(emptyList(), null, emptyList(), factory.create)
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
            assertSame(VlcAudioPlayerException::class.java.classLoader, resolveClassLoader(null))
        } finally {
            thread.contextClassLoader = previous
        }
    }

    @Test
    fun `an asset is resolved on the classpath and a miss falls back to the path itself`() {
        val factory = RecordingFactory()
        val directories: MutableList<String> = mutableListOf("sounds")
        val engine: PlaybackEngine = vlcjAudioEngine(emptyList(), null, directories, factory.create)
        // The list the caller still holds changes after creation: the engine keeps what it was given.
        directories.clear()
        runBlocking { withTimeout(10_000L) { engine.load(AudioSource.Asset("/tone-440hz-1s.mp3")) } }
        runBlocking { withTimeout(10_000L) { engine.load(AudioSource.Asset("nothing-here.mp3")) } }
        assertEquals(
            listOf<VideoSource>(VideoSource.Asset("tone-440hz-1s.mp3"), VideoSource.Asset("nothing-here.mp3")),
            factory.fake.loadedSources.toList(),
        )
    }

    @Test
    fun `a player built on the public factory keeps the config range inside the libVLC range`() {
        val wide: AudioPlayer = createVlcjAudioPlayer(AudioPlayerConfig(maxPlaybackSpeed = 64f))
        val inside: AudioPlayer =
            createVlcjAudioPlayer(AudioPlayerConfig(minPlaybackSpeed = 0.5f, maxPlaybackSpeed = 2f))
        try {
            assertEquals(32f, wide.playbackSpeedRange.endInclusive)
            assertEquals(AudioPlayerConfig.DEFAULT_MIN_PLAYBACK_SPEED..32f, wide.playbackSpeedRange)
            assertEquals(0.5f..2f, inside.playbackSpeedRange)
            assertIs<PlayerState.Idle>(wide.stateFlow.value)
        } finally {
            wide.release()
            inside.release()
        }
    }
}
