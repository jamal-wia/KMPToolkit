package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TestRule

/**
 * The audio player where libVLC cannot be used, on every machine: a libVLC that refuses its arguments reaches the same
 * typed failure as a missing one (the video engine reports both as `VlcUnavailableException`), shown here through the
 * engine seam so this default-gate test never starts libVLC with a refused option and cannot depend on the host.
 */
class VlcAudioNoVlcTest {

    private companion object {
        val REFUSED_ARGS: List<String> = listOf("--kmptoolkit-no-such-libvlc-option")
    }

    @get:Rule
    val hangDump: TestRule = HangDump.rule()

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video.")) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    @Test
    fun `the probe never throws and answers the same twice`() {
        val first: Boolean = isVlcAudioPlayerAvailable()
        assertEquals(first, isVlcAudioPlayerAvailable())
    }

    /** A video engine whose libVLC refuses its arguments: [load] throws what the video engine throws for it. */
    private class RefusingVideo(
        private val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L),
    ) : VideoPlaybackEngine by fake {
        var loads: Int = 0
        var disposals: Int = 0

        override suspend fun load(source: VideoSource) {
            loads++
            throw VlcUnavailableException(
                "libvlc could not be initialised with arguments $REFUSED_ARGS",
                IllegalStateException("unknown option"),
            )
        }

        override fun dispose() {
            disposals++
        }
    }

    // Through the seam, not through libVLC: the real refusal of an unknown option is the video engine's contract
    // (VlcjVideoPlayerFactoryTest) and the real-libVLC check of this one is VlcAudioRefusedOptionRealMediaTest, in the
    // real-media tier. A fresh JVM whose first libVLC use is a refused option wedged on Windows under load (x44), so the
    // default gate must not depend on it.
    @Test
    fun `a player whose libVLC refuses its arguments reports Unavailable from prepare and stays usable`() {
        val directory: File = AudioClips.privateDirectory()
        val video = RefusingVideo()
        var seenArgs: List<String>? = null
        val player: AudioPlayer = createAudioPlayer(
            engine = vlcjAudioEngine(REFUSED_ARGS, null, emptyList()) { args: List<String>, _: ClassLoader ->
                seenArgs = args
                video
            },
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = Dispatchers.Default,
        )
        try {
            assertEquals(REFUSED_ARGS, seenArgs, "the engine is built with the arguments the app passed")
            val file: File = AudioClips.copyTo(directory, AudioClips.MP3)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            repeat(2) { attempt: Int ->
                runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File(file.absolutePath)) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "attempt $attempt: $state")
                assertIs<VlcAudioPlayerException.Unavailable>(state.cause, "attempt $attempt: ${state.cause}")
                assertEquals(emptyList(), videoTypesInChain(state.cause), "chain of ${state.cause}")
            }
            assertEquals(2, video.loads, "each prepare asked the engine again")
        } finally {
            player.release()
            directory.deleteRecursively()
        }
        assertEquals(1, video.disposals, "release disposed the engine once")
    }

    @Test
    fun `a missing file is reported as such whether or not VLC is there`() {
        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File("/nonexistent/kmptoolkit/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertIs<java.io.FileNotFoundException>(state.cause, "cause ${state.cause}")
        } finally {
            player.release()
        }
    }
}
