package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.createVlcjVideoEngine
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * 200 prepare/unload cycles over a local file leave nothing of the engine behind (plan 6.4). What is counted is what the
 * engine owns, not total threads: the live sources the engine holds (loads minus releases, counted by a decorator
 * around the real video engine), threads whose names start with `kmptoolkit-` (the engine's one teardown thread at most), and non-daemon threads. Local files
 * only. A bounded hang wait on every prepare, never a sleep.
 */
@OptIn(ToolkitInternalApi::class)
class VlcAudioChurnRealMediaTest {

    @BeforeTest
    fun setUp() = assumeVlc()

    private class Counting(private val inner: VideoPlaybackEngine) : VideoPlaybackEngine by inner {
        val loads: MutableStateFlow<Int> = MutableStateFlow(0)
        val releases: MutableStateFlow<Int> = MutableStateFlow(0)
        val disposes: MutableStateFlow<Int> = MutableStateFlow(0)

        override suspend fun load(source: io.github.jamal_wia.kmptoolkit.video.player.VideoSource) {
            loads.update { it + 1 }
            inner.load(source)
        }

        override fun release() {
            releases.update { it + 1 }
            inner.release()
        }

        override fun dispose() {
            disposes.update { it + 1 }
            inner.dispose()
        }
    }

    private fun toolkitThreads(): Int = Thread.getAllStackTraces().keys.count { it.name.startsWith("kmptoolkit-") }

    private fun nonDaemonThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && !it.isDaemon }

    @Test
    fun `two hundred prepare and unload cycles leave no engine resource behind`() {
        val directory: File = AudioClips.privateDirectory()
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.WAV)
            lateinit var counting: Counting
            val player: AudioPlayer = createAudioPlayer(
                vlcjAudioEngine(emptyList(), null, emptyList()) { args: List<String>, loader: ClassLoader ->
                    Counting(createVlcjVideoEngine(args, loader)).also { counting = it }
                },
            )
            fun cycle(index: Int) {
                assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.File(file.absolutePath)), "cycle $index")
                player.unload()
                assertEquals(PlayerState.Idle, player.stateFlow.value, "cycle $index")
                val live: Int = counting.loads.value - counting.releases.value
                assertTrue(live <= 0, "cycle $index: $live source(s) still held after unload")
            }
            try {
                repeat(WARM_UP) { cycle(-it - 1) }
                val baseNonDaemon: Int = nonDaemonThreads()
                for (index in 1..CYCLES) cycle(index)
                // The VLCJ engine owns one serial daemon teardown thread (named kmptoolkit-vlcj-teardown, gone after 5 s
                // idle); one engine means at most one, however many cycles ran.
                assertTrue(
                    toolkitThreads() <= 1,
                    "${toolkitThreads()} threads named kmptoolkit-* are alive after $CYCLES cycles (one engine owns at most one)",
                )
                assertTrue(
                    nonDaemonThreads() <= baseNonDaemon,
                    "non-daemon threads grew from $baseNonDaemon to ${nonDaemonThreads()} over $CYCLES cycles",
                )
                assertEquals(WARM_UP + CYCLES, counting.loads.value, "every prepare reached the engine once")
            } finally {
                player.release()
            }
            // release() frees the source and the player's own release() calls the engine's once more, so releases may exceed
            // loads by that one call; fewer releases than loads would be a source left behind.
            assertTrue(
                counting.releases.value >= counting.loads.value,
                "a source is still held: ${counting.loads.value} loads, ${counting.releases.value} releases",
            )
            assertEquals(1, counting.disposes.value, "the engine is disposed exactly once")
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val WARM_UP: Int = 5
        const val CYCLES: Int = 200
    }
}
