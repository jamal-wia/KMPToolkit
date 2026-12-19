package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * An asset load of the vlcj player asks the class loader twice: the bridge looks the path up, then the vlcj video
 * engine resolves it again. Both lookups are abandonable, so a loader that stalls on the second question holds neither a
 * cancelled load nor the application's Dispatchers.IO.
 *
 * Contract: PlaybackEngine "[load] honors cancellation and returns promptly after it, however long the platform's own
 * work takes"; AudioPlayerConfig.loadTimeout "how long prepare waits for the engine to load a source before it ends in
 * Error"; the bridge: lookups "never starve the application's own use of Dispatchers.IO".
 *
 * No libVLC is touched: the stalled lookup answers "not found" once the test lets it go.
 */
class VlcSecondLookupCancelAdvB8Test {

    private val file: File = Files.createTempFile("adv-b8-", ".wav").toFile()
    private val gate = CountDownLatch(1)
    private val scope = CoroutineScope(Dispatchers.Default)

    /** Answers each loader's first question at once and stalls every later one, ignoring interrupts. */
    private inner class SecondQuestionStalls : ClassLoader(null) {
        private val asked = MutableStateFlow(0)
        val stalled = MutableStateFlow(false)

        override fun getResource(name: String): URL? {
            if (asked.getAndUpdate { it + 1 } == 0) return file.toURI().toURL()
            stalled.value = true
            stallingCount.update { it + 1 }
            while (true) {
                try {
                    check(gate.await(BOUND.inWholeSeconds * 6, TimeUnit.SECONDS)) { "the test never opened the gate" }
                    return null
                } catch (ignored: InterruptedException) {
                    // A loader that ignores interrupts.
                }
            }
        }
    }

    private val stallingCount = MutableStateFlow(0)

    @AfterTest
    fun tearDown() {
        gate.countDown()
        scope.cancel()
        file.delete()
    }

    private fun player(loader: ClassLoader, timeout: Duration): AudioPlayer = createVlcjAudioPlayer(
        config = AudioPlayerConfig(loadTimeout = timeout),
        classLoader = loader,
    )

    @Test
    fun `the load timeout ends a prepare whose second asset lookup stalls`(): Unit = runBlocking {
        val loader = SecondQuestionStalls()
        val player: AudioPlayer = player(loader, 500.milliseconds)
        val prepare: Job = scope.launch { player.prepare(AudioSource.Asset("clip.wav")) }
        assertNotNull(withTimeoutOrNull(BOUND) { loader.stalled.first { it } }, "control: the second lookup stalled")

        val ended: Unit? = withTimeoutOrNull(BOUND) { prepare.join() }

        assertNotNull(ended, "prepare still waits for the stalled lookup long after loadTimeout (500 ms)")
        val state = assertIs<PlayerState.Error>(player.stateFlow.value)
        assertIs<AudioPlayerLoadTimeoutException>(state.cause)
        player.release()
    }

    @Test
    fun `a cancelled prepare whose second asset lookup stalls returns`(): Unit = runBlocking {
        val loader = SecondQuestionStalls()
        val player: AudioPlayer = player(loader, 60.seconds)
        val prepare: Job = scope.launch { player.prepare(AudioSource.Asset("clip.wav")) }
        assertNotNull(withTimeoutOrNull(BOUND) { loader.stalled.first { it } }, "control: the second lookup stalled")

        prepare.cancel()

        assertNotNull(withTimeoutOrNull(BOUND) { prepare.join() }, "the cancelled prepare still waits for the lookup")
        assertTrue(prepare.isCancelled)
        player.release()
    }

    @Test
    fun `abandoned asset loads do not starve Dispatchers IO`(): Unit = runBlocking {
        assertNotNull(probeIo(), "control: Dispatchers.IO answers before any load")
        val parallelism: Int = maxOf(IO_DEFAULT_PARALLELISM, Runtime.getRuntime().availableProcessors())
        // Abandoned by cancelling, not by a short load timeout: a timeout runs from the start of prepare, so on a busy
        // host it can end a load before it asks the second question, and that load then stalls nothing.
        val players: List<AudioPlayer> = List(parallelism + 8) { player(SecondQuestionStalls(), 60.seconds) }
        val prepares: List<Job> = players.map { player: AudioPlayer ->
            scope.launch { player.prepare(AudioSource.Asset("clip.wav")) }
        }
        // At least one stall per IO thread for the probe to mean anything, and the control below says so.
        val reached: Int? = withTimeoutOrNull(BOUND) { stallingCount.first { it >= IO_DEFAULT_PARALLELISM } }
        assertEquals(true, reached != null, "control: only ${stallingCount.value} lookups stalled")

        prepares.forEach { it.cancel() }
        assertNotNull(withTimeoutOrNull(BOUND) { prepares.joinAll() }, "a cancelled prepare still waits")

        val answered: Unit? = probeIo()

        gate.countDown()
        assertNotNull(answered, "Dispatchers.IO ran nothing while ${stallingCount.value} abandoned lookups held it")
        players.forEach(AudioPlayer::release)
    }

    private suspend fun probeIo(): Unit? {
        val ran = MutableStateFlow(false)
        val probe: Job = scope.launch(Dispatchers.IO) { ran.value = true }
        val result: Unit? = withTimeoutOrNull(BOUND) { ran.first { it }; Unit }
        probe.cancel()
        return result
    }

    private companion object {
        val BOUND: Duration = 10.seconds
        const val IO_DEFAULT_PARALLELISM: Int = 64
    }
}
