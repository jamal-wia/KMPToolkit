package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Round 8 (breaker at): misuse of the public factory and exception types of the VLC engine.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjSoakAndMisuseR8AdversarialTest {

    @Test
    fun `the public factory with odd arguments settles every prepare and releases cleanly`() = runBlocking {
        withTimeout(120_000L) {
            val argSets: List<List<String>> = listOf(
                emptyList(), listOf(""), listOf("--no-such-option-r8"), listOf("\u0000"), listOf("a".repeat(100_000)),
                List(2_000) { "--quiet" },
            )
            val contexts: List<kotlin.coroutines.CoroutineContext> = listOf(
                kotlin.coroutines.EmptyCoroutineContext, Dispatchers.Unconfined, Dispatchers.IO,
            )
            for (args: List<String> in argSets) {
                for (context in contexts) {
                    val player: VideoPlayer = createVlcjVideoPlayer(VideoPlayerConfig(), context, args)
                    player.prepare(VideoSource.File(File("no-such-file-r8.mp4").path))
                    val state: VideoPlayerState = player.stateFlow.value
                    assertTrue(state is VideoPlayerState.Error || state is VideoPlayerState.Ready, "settled on $state")
                    player.play(); player.seekTo(Long.MAX_VALUE); player.setPlaybackSpeed(Float.NaN)
                    player.release(); player.release()
                }
            }
            val cancelled: Job = Job().also { it.cancel() }
            val player: VideoPlayer = createVlcjVideoPlayer(VideoPlayerConfig(), cancelled + Dispatchers.Default, emptyList())
            player.prepare(VideoSource.File("x"))
            player.release()
            assertEquals(isVlcAvailable(), isVlcAvailable())
        }
    }

    @Test
    fun `the public exceptions accept empty and huge messages and keep their causes`() {
        val cause = RuntimeException("c")
        for (message: String in listOf("", "x".repeat(1_000_000), "\u0000")) {
            assertEquals(message, VlcUnavailableException(message).message)
            assertEquals(cause, VlcUnavailableException(message, cause).cause)
            assertEquals(message, VlcPlaybackException(message).message)
            assertTrue(VlcPlaybackException(message).toString().isNotEmpty())
        }
        assertTrue(VlcUnavailableException("m") is IllegalStateException)
    }
}
