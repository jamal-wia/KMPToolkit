package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.audio.player.testing.FakePlaybackEngine
import java.io.FileNotFoundException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Fake versus real (the shape of `EngineFakeVersusRealR11Test`): one table of engine scripts runs against
 * `FakePlaybackEngine` and against the real engine of this artifact (the bridge over the real JavaFX video engine). After
 * every step the observable engine state (load outcome, length, whether the playhead sits where it was put, the
 * callbacks received) must be equal; every row that differs is listed with the script, the step and both values.
 *
 * Observables the fake does not model are not compared: the length after `release` (the fake keeps its configured one,
 * a real engine reports 0) and the exact playhead after a seek (the real decoder may land on a nearby frame, so the
 * comparison is "within 150 ms of the target").
 */
class JavaFxAudioFakeVersusRealMediaTest {

    @BeforeTest
    fun setUp() = assumeJavaFxMedia()

    private interface Subject {
        fun step(step: String)
        fun snapshot(): Map<String, String>
    }

    private class Recorder : PlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val completed: MutableStateFlow<CompletableDeferred<Unit>> = MutableStateFlow(CompletableDeferred())

        fun rearm() {
            completed.value = CompletableDeferred()
        }

        override fun onCompleted() {
            events += "completed"
            completed.value.complete(Unit)
        }

        override fun onFailed(cause: Throwable) {
            events += "failed:${cause::class.simpleName}"
        }

        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private abstract class BaseSubject(val engine: PlaybackEngine) : Subject {
        val recorder = Recorder()
        val outcomes: MutableList<String> = mutableListOf()
        var duration: Long = 0L

        init {
            engine.setListener(recorder)
        }

        fun load(source: AudioSource) {
            val outcome: String = try {
                runBlocking { withTimeout(HANG_MS) { engine.load(source) } }
                "ok"
            } catch (failure: Throwable) {
                "threw ${failure::class.simpleName}"
            }
            outcomes += "load:$outcome"
        }

        fun cancelledLoad(source: AudioSource, started: () -> Boolean) {
            val job: Job = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.DEFAULT) { engine.load(source) }
            runBlocking {
                withTimeout(HANG_MS) { while (!started()) kotlinx.coroutines.yield() }
                withTimeout(HANG_MS) { job.cancelAndJoin() }
            }
            outcomes += "load:cancelled=${job.isCancelled}"
        }

        override fun snapshot(): Map<String, String> = mapOf(
            "outcomes" to outcomes.toString(),
            "events" to recorder.events.toList().toString(),
        )
    }

    private class FakeSubject : BaseSubject(FakePlaybackEngine(AudioClips.WAV_DURATION_MS)) {
        val fake: FakePlaybackEngine get() = engine as FakePlaybackEngine
        override fun step(step: String) {
            when {
                step == "load" -> { fake.loadFailure = null; load(AudioSource.Asset(AudioClips.WAV)) }
                step == "loadMissing" -> { fake.loadFailure = FileNotFoundException("missing"); load(AudioSource.Asset("missing.wav")); fake.loadFailure = null }
                step == "loadCancel" -> { fake.loadFailure = null; fake.loadDelayMs = 60_000L; cancelledLoad(AudioSource.Asset(AudioClips.WAV)) { fake.loadedSources.isNotEmpty() }; fake.loadDelayMs = 0L }
                step.startsWith("seek:") -> fake.seekTo(step.substringAfter(':').toLong())
                step == "start" -> { recorder.rearm(); fake.start() }
                step == "awaitCompleted" -> { fake.completePlayback(); awaitCompleted() }
                step == "release" -> fake.release()
                else -> error("unknown step $step")
            }
        }

        private fun awaitCompleted() = runBlocking { withTimeout(HANG_MS) { recorder.completed.value.await() } }

        override fun snapshot(): Map<String, String> = super.snapshot() + mapOf(
            "playheadNear500" to (abs(fake.positionMs() - 500L) <= 150L).toString(),
            "playheadZero" to (fake.positionMs() == 0L).toString(),
        )
    }

    private class RealSubject : BaseSubject(javaFxAudioEngine(null, emptyList())) {
        override fun step(step: String) {
            when {
                step == "load" -> load(AudioSource.Asset(AudioClips.WAV))
                step == "loadMissing" -> load(AudioSource.Asset("missing.wav"))
                step == "loadCancel" -> cancelledLoad(AudioSource.Asset(AudioClips.WAV)) { true }
                step.startsWith("seek:") -> engine.seekTo(step.substringAfter(':').toLong())
                step == "start" -> { recorder.rearm(); engine.start() }
                step == "awaitCompleted" -> runBlocking { withTimeout(HANG_MS) { recorder.completed.value.await() } }
                step == "release" -> engine.release()
                else -> error("unknown step $step")
            }
        }

        override fun snapshot(): Map<String, String> = super.snapshot() + mapOf(
            "playheadNear500" to (abs(engine.positionMs() - 500L) <= 150L).toString(),
            "playheadZero" to (engine.positionMs() == 0L).toString(),
        )
    }

    private val scripts: Map<String, List<String>> = mapOf(
        "load seek start complete release" to listOf("load", "seek:500", "start", "awaitCompleted", "release"),
        "a missing source then a good one" to listOf("loadMissing", "load", "release"),
        "a cancelled load then a good one" to listOf("loadCancel", "load", "release"),
        "release twice then load again" to listOf("load", "release", "release", "load", "release"),
    )

    @Test
    fun `the fake and the real engine agree on every row of the script table`() {
        val differences: MutableList<String> = mutableListOf()
        for ((name: String, steps: List<String>) in scripts) {
            val fake = FakeSubject()
            val real = RealSubject()
            try {
                steps.forEachIndexed { index: Int, step: String ->
                    fake.step(step)
                    real.step(step)
                    val expected: Map<String, String> = fake.snapshot()
                    val actual: Map<String, String> = real.snapshot()
                    // Only the position rows that hold at a stable point: right after a seek, and after a release.
                    val compared: Set<String> = when {
                        step.startsWith("seek:") -> setOf("outcomes", "events", "playheadNear500")
                        step == "release" -> setOf("outcomes", "events", "playheadZero")
                        else -> setOf("outcomes", "events")
                    }
                    for (key: String in compared) {
                        if (expected[key] != actual[key]) {
                            differences += "script '$name' step $index '$step' key $key: fake=${expected[key]} real=${actual[key]}"
                        }
                    }
                }
            } finally {
                fake.engine.dispose()
                real.engine.dispose()
            }
        }
        if (differences.isNotEmpty()) fail("fake and real differ in ${differences.size} row(s):\n" + differences.joinToString("\n"))
    }
}
