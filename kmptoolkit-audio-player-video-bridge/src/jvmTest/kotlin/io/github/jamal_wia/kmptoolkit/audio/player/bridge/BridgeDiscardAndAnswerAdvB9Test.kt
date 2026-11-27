@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.FileNotFoundException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The bridge's KDoc: "when the video engine's own load throws, it releases the video engine if an earlier load
 * succeeded and was not released since" and "an abandoned lookup publishes nothing"; PlaybackEngine.load: "must leave
 * nothing playable behind" when it fails. The video engine here keeps the source it holds when a load fails.
 */
class BridgeDiscardAndAnswerAdvB9Test {

    private enum class Step { Success, VideoFailure, VideoOwnCancellation, LookupFailure, Release }

    private class StubbornVideo(private val scripted: ScriptedVideoEngine) : VideoPlaybackEngine by scripted {
        private val failureCell: MutableStateFlow<Throwable?> = MutableStateFlow(null)
        var failure: Throwable?
            get() = failureCell.value
            set(value) {
                failureCell.value = value
            }

        override suspend fun load(source: VideoSource) {
            failure?.let { throw it }
            scripted.load(source)
        }
    }

    private val scripted = ScriptedVideoEngine()
    private val video = StubbornVideo(scripted)

    private fun run(engine: PlaybackEngine, step: Step): Throwable? {
        video.failure = when (step) {
            Step.VideoFailure -> FileNotFoundException("/next")
            Step.VideoOwnCancellation -> CancellationException("the engine's own")
            else -> null
        }
        if (step == Step.Release) {
            engine.release()
            return null
        }
        val source: AudioSource = if (step == Step.LookupFailure) AudioSource.Asset("/ ") else AudioSource.File("/next")
        return runBlocking { withTimeout(HANG_BOUND_MS) { runCatching { engine.load(source) }.exceptionOrNull() } }
    }

    @Test
    fun `a video load that fails after a release adds no release of its own`() {
        val engine: PlaybackEngine = bridgeOver(video)
        run(engine, Step.Success)
        assertTrue(scripted.holdsSource, "control: the first source is held")
        run(engine, Step.Release)

        assertIs<Mapped>(run(engine, Step.VideoFailure))

        assertEquals(1, scripted.releaseCount.get())
    }

    @Test
    fun `a video load that fails after a discarding lookup failure adds no second release`() {
        val engine: PlaybackEngine = bridgeOver(video)
        run(engine, Step.Success)
        run(engine, Step.LookupFailure)
        assertEquals(1, scripted.releaseCount.get(), "control: the lookup failure discarded the source")

        assertIs<Mapped>(run(engine, Step.VideoFailure))

        assertEquals(1, scripted.releaseCount.get())
    }

    @Test
    fun `random loads and releases never leave a source behind a failed load and release only as documented`() {
        val seed = 909
        val random = Random(seed)
        repeat(300) { walk: Int ->
            val walkVideo = ScriptedVideoEngine()
            val failing = StubbornVideo(walkVideo)
            val engine: PlaybackEngine = bridgeOver(failing)
            var held = false
            var releases = 0
            val history = mutableListOf<Step>()
            repeat(12) {
                val step: Step = Step.entries[random.nextInt(Step.entries.size)]
                history += step
                failing.failure = when (step) {
                    Step.VideoFailure -> FileNotFoundException("/next")
                    Step.VideoOwnCancellation -> CancellationException("the engine's own")
                    else -> null
                }
                val thrown: Throwable? = if (step == Step.Release) {
                    engine.release()
                    null
                } else {
                    val source: AudioSource =
                        if (step == Step.LookupFailure) AudioSource.Asset("/ ") else AudioSource.File("/next")
                    runBlocking { withTimeout(HANG_BOUND_MS) { runCatching { engine.load(source) }.exceptionOrNull() } }
                }
                when (step) {
                    Step.Success -> held = true
                    Step.Release, Step.LookupFailure -> {
                        held = false
                        releases++
                    }
                    Step.VideoFailure, Step.VideoOwnCancellation -> {
                        if (held) releases++
                        held = false
                    }
                }
                val context = "seed $seed, walk $walk, $history"
                assertEquals(step == Step.Success || step == Step.Release, thrown == null, context)
                if (thrown != null) assertIs<Mapped>(thrown, context)
                assertEquals(held, walkVideo.holdsSource, context)
                assertEquals(releases, walkVideo.releaseCount.get(), context)
            }
        }
    }

    @Test
    fun `a lookup abandoned by cancel never reaches the hook when it returns late`() {
        val gates: Map<String, CountDownLatch> = (0..LOOKUPS).associate { "stuck$it" to CountDownLatch(1) }
        val entered: Map<String, CountDownLatch> = (0..LOOKUPS).associate { "stuck$it" to CountDownLatch(1) }
        val loader: ClassLoader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                val gate: CountDownLatch = gates[name] ?: return null
                entered.getValue(name).countDown()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // ignores interrupts on purpose
                    }
                }
                return null
            }
        }
        val answered: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        val engine: PlaybackEngine = videoBackedPlaybackEngine(
            video = scripted,
            classLoader = loader,
            assetDirectories = emptyList(),
            supportedSpeedRange = DEFAULT_RANGE,
            onAssetResolved = { name: String, _: URL? -> answered.update { it + name } },
            mapFailure = { it },
        )
        fun abandon(name: String): Unit = runBlocking {
            val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset(name)) }
            assertTrue(entered.getValue(name).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "$name never reached the loader")
            withTimeout(HANG_BOUND_MS) { job.cancelAndJoin() }
        }
        try {
            abandon("stuck0")
            runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("next")) } }
            gates.getValue("stuck0").countDown()
            // The engine holds at most LOOKUPS lookups at once: all of these reaching the loader proves that the first
            // abandoned one has ended and given its place back, whatever it did on its way out.
            (1..LOOKUPS).forEach { abandon("stuck$it") }

            assertEquals(listOf("next"), answered.value)
            assertEquals(listOf<VideoSource>(VideoSource.Asset("next")), scripted.loaded.toList())
        } finally {
            gates.values.forEach { it.countDown() }
            engine.dispose()
        }
    }

    private companion object {
        const val LOOKUPS: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
    }
}
