// Suspects r1-S1 (equal listener replaced, tests aValueEqualListenerInstalledSecondReplacesTheFirstAndAloneHearsTheNextEvent and
// aValueEqualListenerInstalledFromABackgroundThreadReplacesTheFirst) and r1-S2 (equal teardown hook, test
// aValueEqualTearDownHookInstalledSecondReplacesTheFirst). Run: copy to
// kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/AvPlayerEngineEqualCellsAdvI1Test.kt and
//   ./gradlew :kmptoolkit-audio-player:iosSimulatorArm64Test --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineEqualCellsAdvI1Test'
// (the two control tests in this class are green; the committed AvPlayerEngineEqualCellsControlsAdvI1Test holds them too).
package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayerItem

/**
 * Unit I, round 1 (attack character catalogue): equal-but-distinct objects in the engine's raw cells (decision D-9).
 * `PlaybackEngine.setListener` "installs the callback sink for asynchronous events, replacing any previous one": a
 * plain field replaced by an object that happens to be `equals()` to the old one still changes hands, while a
 * `MutableStateFlow` that stores the object itself drops an equal write and keeps the OLD object.
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineEqualCellsAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** Two instances with the same key are `equals()`; each counts its own completions. */
    private class KeyedListener(val key: String) : PlaybackEngineListener {
        val completions: AtomicInt = AtomicInt(0)
        override fun onCompleted() {
            completions.addAndGet(1)
        }

        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun equals(other: Any?): Boolean = other is KeyedListener && other.key == key
        override fun hashCode(): Int = key.hashCode()
    }

    /** A function value that is `equals()` to another with the same key and counts its own calls. */
    private class KeyedHook(val key: String) : () -> Unit {
        val calls: AtomicInt = AtomicInt(0)
        override fun invoke() {
            calls.addAndGet(1)
        }

        override fun equals(other: Any?): Boolean = other is KeyedHook && other.key == key
        override fun hashCode(): Int = key.hashCode()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    /** setListener: "replacing any previous one" - an equal() listener installed second replaces the first. */
    @Test
    fun aValueEqualListenerInstalledSecondReplacesTheFirstAndAloneHearsTheNextEvent() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val first = KeyedListener("sink")
        val second = KeyedListener("sink")
        engine.setListener(first)
        engine.setListener(second)
        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())
        awaitCondition("a completion reaching a listener") { first.completions.value + second.completions.value > 0 }
        drainMain()
        engine.release()
        assertEquals(0, first.completions.value, "the replaced listener heard the completion")
        assertEquals(1, second.completions.value, "the listener installed last did not hear the completion")
    }

    /** The same from a background thread: the replacement may come from any thread. */
    @Test
    fun aValueEqualListenerInstalledFromABackgroundThreadReplacesTheFirst() {
        val engine: AvPlayerEngine = newEngine()
        val first = KeyedListener("sink")
        val second = KeyedListener("sink")
        engine.setListener(first)
        onBackgroundWhileMainIsBlocked { engine.setListener(second) }
        runPumped {
            engine.load(AudioSource.File(movie.path))
            postPlayedToEnd(engine.itemOnMain())
            awaitCondition("a completion reaching a listener") { first.completions.value + second.completions.value > 0 }
            drainMain()
            engine.release()
        }
        assertEquals(0, first.completions.value, "the replaced listener heard the completion")
        assertEquals(1, second.completions.value, "the listener installed last did not hear the completion")
    }

    /** Control: with a detach in between the equal listener is installed and heard (the cell changes value). */
    @Test
    fun anEqualListenerInstalledAfterADetachHearsTheEventAndTheDetachedOneDoesNot() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val first = KeyedListener("sink")
        val second = KeyedListener("sink")
        engine.setListener(first)
        engine.setListener(null)
        engine.setListener(second)
        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())
        awaitCondition("a completion reaching a listener") { second.completions.value > 0 }
        drainMain()
        engine.release()
        assertEquals(0, first.completions.value, "control: the detached listener heard a completion")
        assertEquals(1, second.completions.value, "control: the listener installed after the detach missed it")
    }

    /** Control: listeners that are not equal replace each other, so the test machinery can see a replacement. */
    @Test
    fun aDifferentListenerInstalledSecondAloneHearsTheNextEvent() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val first = KeyedListener("one")
        val second = KeyedListener("two")
        engine.setListener(first)
        engine.setListener(second)
        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())
        awaitCondition("a completion reaching a listener") { first.completions.value + second.completions.value > 0 }
        drainMain()
        engine.release()
        assertEquals(0, first.completions.value, "control: the replaced listener heard a completion")
        assertEquals(1, second.completions.value, "control: the replacement missed the completion")
    }

    /** The teardown-observer hook cell is the same shape: an equal function installed second replaces the first. */
    @Test
    fun aValueEqualTearDownHookInstalledSecondReplacesTheFirst() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val first = KeyedHook("hook")
        val second = KeyedHook("hook")
        engine.tearDownObserver = first
        engine.tearDownObserver = second
        engine.load(AudioSource.File(movie.path))
        engine.release()
        awaitCondition("the teardown hook to run") { first.calls.value + second.calls.value > 0 }
        drainMain()
        assertEquals(0, first.calls.value, "the replaced hook ran")
        assertEquals(1, second.calls.value, "the hook installed last did not run")
    }
}
