package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.audio.player.testing.FakePlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The engine conformance suite of PLAN 6.2: what every [PlaybackEngine] has to do, written once. An engine's own test
 * class extends it and says how to build the engine ([newSubject]); the platform engines (Android, iOS) add their
 * subclass in their own source set, because a shared base class cannot cross modules. Clauses are the contract of
 * `PlaybackEngine`'s KDoc, not what one implementation happens to do.
 *
 * Time is virtual ([runTest]); an engine that waits on real threads overrides [runEngineTest].
 */
abstract class PlaybackEngineContractTest {

    /** What a clause needs from the engine under test, beyond the public interface. */
    interface Subject {
        val engine: PlaybackEngine

        /** A source the engine loads successfully. */
        val source: AudioSource

        /** Makes the next [PlaybackEngine.load] suspend until cancelled (a native side that never answers). */
        fun neverCompleteNextLoad()

        /** Makes the next [PlaybackEngine.load] throw. */
        fun failNextLoad()
    }

    /** Builds a fresh engine and its handles. Called once per test. */
    protected abstract fun newSubject(): Subject

    /**
     * Asserts that [subject]'s engine holds nothing after an abandoned load. The default checks what every engine can
     * express, the playhead; a platform engine that knows more (its handle, its length) overrides it. The scripted
     * doubles report their configured length whatever is loaded (see `06-testing.md`, "Where the fake differs"), so the
     * length is not part of the default.
     *
     * A platform subclass (the Android, iOS and desktop engines) MUST override this with a handle check: the default
     * proves only that the playhead is `0`, which an engine that leaked its native handle also satisfies.
     */
    protected open fun assertNothingLoaded(subject: Subject) {
        assertEquals(0L, subject.engine.positionMs(), "the playhead survived the abandoned load")
    }

    /** Runs a clause; the default is virtual time. */
    protected open fun runEngineTest(body: suspend TestScope.() -> Unit): TestResult = runTest { body() }

    private class Recorder : PlaybackEngineListener {
        var calls: Int = 0
        override fun onCompleted() { calls++ }
        override fun onFailed(cause: Throwable) { calls++ }
        override fun onBufferingChanged(isBuffering: Boolean) { calls++ }
    }

    @Test
    fun `release is idempotent`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.engine.load(subject.source)
        subject.engine.release()
        subject.engine.release()
        subject.engine.release()
    }

    @Test
    fun `release is safe after a failed load and on an engine that never loaded`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.engine.release()
        subject.failNextLoad()
        runCatching { subject.engine.load(subject.source) }
        subject.engine.release()
        subject.engine.release()
    }

    @Test
    fun `load after release works and an engine stays reusable across sources`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.engine.load(subject.source)
        subject.engine.release()
        subject.engine.load(subject.source)
        subject.engine.start()
        subject.engine.release()
        subject.engine.load(subject.source)
        subject.engine.release()
    }

    @Test
    fun `a cancelled load that would never complete returns and leaves nothing loaded`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.neverCompleteNextLoad()
        val entered = CompletableDeferred<Unit>()
        val loading: Job = launch(start = CoroutineStart.UNDISPATCHED) {
            entered.complete(Unit)
            subject.engine.load(subject.source)
        }
        runCurrent()
        assertTrue(entered.isCompleted)
        assertTrue(loading.isActive, "the load finished by itself, so the clause proves nothing")

        loading.cancel()
        loading.join()

        assertTrue(loading.isCancelled)
        assertNothingLoaded(subject)
        // The engine is reusable after the abandoned load.
        subject.engine.release()
    }

    @Test
    fun `no listener call after release returns`() = runEngineTest {
        val subject: Subject = newSubject()
        val recorder = Recorder()
        subject.engine.setListener(recorder)
        subject.engine.load(subject.source)
        subject.engine.start()
        subject.engine.release()
        val callsAtRelease: Int = recorder.calls

        subject.engine.pause()
        subject.engine.seekTo(1_000L)
        subject.engine.setSpeed(1.5f)
        subject.engine.setVolume(0.5f)
        subject.engine.setLooping(true)
        subject.engine.setListener(null)

        assertEquals(callsAtRelease, recorder.calls)
    }

    @Test
    fun `wrong-state transport and settings calls do not throw`() = runEngineTest {
        val subject: Subject = newSubject()
        val engine: PlaybackEngine = subject.engine
        // Nothing loaded.
        engine.start()
        engine.pause()
        engine.seekTo(5_000L)
        engine.seekTo(0L)
        engine.setSpeed(2f)
        engine.setVolume(0.3f)
        engine.setLooping(true)
        engine.setLooping(false)
        // Loaded, then released.
        engine.load(subject.source)
        engine.release()
        engine.start()
        engine.pause()
        engine.seekTo(Long.MAX_VALUE / 1_000_000L)
        engine.setSpeed(0.5f)
        engine.setVolume(0f)
        engine.setLooping(true)
    }

    @Test
    fun `getters never answer a negative value and the playhead is zero before a load and after a release`() = runEngineTest {
        val subject: Subject = newSubject()
        assertEquals(0L, subject.engine.positionMs())
        assertTrue(subject.engine.durationMs() >= 0L)
        subject.engine.load(subject.source)
        subject.engine.seekTo(1_000L)
        assertTrue(subject.engine.durationMs() >= 0L)
        assertTrue(subject.engine.positionMs() >= 0L)
        subject.engine.release()
        assertEquals(0L, subject.engine.positionMs())
        assertTrue(subject.engine.durationMs() >= 0L)
    }

    @Test
    fun `setVolume and setLooping work in any state`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.engine.setVolume(0.2f)
        subject.engine.setLooping(true)
        subject.engine.load(subject.source)
        subject.engine.setVolume(0.9f)
        subject.engine.setLooping(false)
        subject.engine.start()
        subject.engine.setVolume(0f)
        subject.engine.pause()
        subject.engine.setVolume(1f)
        subject.engine.release()
        subject.engine.setVolume(0.4f)
        subject.engine.setLooping(true)
    }

    @Test
    fun `supportedSpeedRange is constant and valid`() = runEngineTest {
        val subject: Subject = newSubject()
        val first: ClosedFloatingPointRange<Float> = subject.engine.supportedSpeedRange
        subject.engine.load(subject.source)
        subject.engine.release()
        assertEquals(first, subject.engine.supportedSpeedRange)
        assertFalse(first.start.isNaN() || first.endInclusive.isNaN())
        assertTrue(first.start >= 0f && first.endInclusive >= first.start)
    }

    @Test
    fun `dispose after release is safe and the engine tolerates a second dispose`() = runEngineTest {
        val subject: Subject = newSubject()
        subject.engine.load(subject.source)
        subject.engine.release()
        subject.engine.dispose()
    }
}

/** The conformance suite against [FakePlaybackEngine]. */
class FakePlaybackEngineConformanceTest : PlaybackEngineContractTest() {
    override fun newSubject(): Subject {
        val fake = FakePlaybackEngine()
        return object : Subject {
            override val engine: PlaybackEngine = fake
            override val source: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
            override fun neverCompleteNextLoad() {
                fake.loadDelayMs = Long.MAX_VALUE
            }
            override fun failNextLoad() {
                fake.loadFailure = IllegalStateException("scripted load failure")
            }
        }
    }
}

/** The conformance suite against the module's own [RecordingPlaybackEngine]: it must honour the contract it tests with. */
class RecordingPlaybackEngineConformanceTest : PlaybackEngineContractTest() {
    override fun newSubject(): Subject {
        val recording = RecordingPlaybackEngine()
        return object : Subject {
            override val engine: PlaybackEngine = recording
            override val source: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
            override fun neverCompleteNextLoad() {
                recording.loadDelayMs = Long.MAX_VALUE
            }
            override fun failNextLoad() {
                recording.loadFailure = IllegalStateException("scripted load failure")
            }
        }
    }
}
