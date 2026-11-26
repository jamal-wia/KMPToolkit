package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.RemoteFormat
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** One test per row of the mapping table of the bridge (PLAN 3.6). */
class VideoBackedMappingTest {

    @Test
    fun `file and remote sources map to the video sources of the same value`() = runBlocking {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.load(AudioSource.File("/music/a b.mp3"))
        engine.load(AudioSource.Remote("https://example.test/a.mp3?x=1"))

        val file = assertIs<VideoSource.File>(video.loadedSources[0])
        assertEquals("/music/a b.mp3", file.path)
        val remote = assertIs<VideoSource.Remote>(video.loadedSources[1])
        assertEquals("https://example.test/a.mp3?x=1", remote.url)
        assertTrue(remote.headers.isEmpty(), "audio sources carry no headers")
        assertEquals(RemoteFormat.Auto, remote.format)
    }

    @Test
    fun `an asset becomes a video asset`() = runBlocking {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.load(AudioSource.Asset("sounds/ding.mp3"))

        assertEquals(VideoSource.Asset("sounds/ding.mp3"), video.loadedSources.single())
    }

    @Test
    fun `transport and settings are forwarded one to one`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.start()
        engine.pause()
        engine.setSpeed(1.5f)
        engine.setVolume(0.25f)
        engine.setLooping(true)
        engine.setLooping(false)
        engine.seekTo(777L)
        engine.release()
        engine.dispose()

        assertEquals(
            listOf(
                "start", "pause", "setSpeed(1.5)", "setVolume(0.25)", "setLooping(true)", "setLooping(false)",
                "seekTo(777)", "release", "dispose",
            ),
            video.calls.toList(),
        )
    }

    @Test
    fun `duration and position are read from the video engine`() = runBlocking {
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine())
        engine.load(AudioSource.File("/a.mp3"))

        assertEquals(4_200L, engine.durationMs())
        assertEquals(1_300L, engine.positionMs())
    }

    @Test
    fun `the supported speed range is the constructor value`() {
        val range = 0.03125f..32f

        assertEquals(range, bridgeOver(ScriptedVideoEngine(), range = range).supportedSpeedRange)
    }

    @Test
    fun `seek is capped at the engine limit and never negative`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.seekTo(Long.MAX_VALUE)
        engine.seekTo(Long.MAX_VALUE / 1_000_000L + 1L)
        engine.seekTo(Long.MAX_VALUE / 1_000_000L)
        engine.seekTo(-5L)
        engine.seekTo(Long.MIN_VALUE)
        engine.seekTo(0L)

        val cap: Long = Long.MAX_VALUE / 1_000_000L
        assertEquals(listOf(cap, cap, cap, 0L, 0L, 0L), video.seekTargets)
    }

    @Test
    fun `completion and buffering are forwarded and a picture size is ignored`() {
        val video = FakeVideoPlaybackEngine(durationMs = 1_000L)
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)

        video.reportBuffering(true)
        video.reportVideoSize(VideoSize(640, 480))
        video.reportVideoSize(null)
        video.reportBuffering(false)
        video.completePlayback()

        assertEquals(listOf("buffering=true", "buffering=false", "completed"), listener.events.toList())
    }

    @Test
    fun `a failure is mapped before it reaches the listener`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        val raw = IllegalStateException("decoder died")

        video.failPlayback(raw)

        val mapped = assertIs<Mapped>(listener.failures.single())
        assertSame(raw, mapped.original)
    }

    @Test
    fun `a listener that is replaced stops hearing and the new one hears`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val first = RecordingListener()
        val second = RecordingListener()
        engine.setListener(first)
        engine.setListener(second)

        video.reportBuffering(true)

        assertTrue(first.events.isEmpty())
        assertEquals(listOf("buffering=true"), second.events.toList())
    }

    @Test
    fun `a null listener detaches from the video engine`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        assertTrue(video.hasListener)

        engine.setListener(null)
        video.completePlayback()

        assertFalse(video.hasListener)
        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `a failure mapper that throws delivers what it threw, never the raw video cause`() {
        val video = FakeVideoPlaybackEngine()
        val mapperBug = IllegalStateException("mapper bug")
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { _: Throwable -> throw mapperBug })
        val listener = RecordingListener()
        engine.setListener(listener)
        val raw = RuntimeException("raw")

        video.failPlayback(raw)

        assertSame(mapperBug, listener.failures.single())
    }
}
